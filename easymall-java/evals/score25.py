"""从冻结标签、隔离库快照和逐轮记录离线复算。原始结果不可因失败被剔除。"""
import json
import sys
from collections import Counter, defaultdict
from pathlib import Path
from statistics import mean, median

from phase25 import frozen, LOCK, SUITES
from run import digest, FIXTURE
from score import evaluate, read_jsonl, parse_json, fraction, p95, recall


def read(path):
    return json.loads(path.read_text(encoding='utf8'))


def write(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + '\n', encoding='utf8')


def distribution(values):
    sample = [v for v in values if v is not None]
    return dict(n=len(sample), mean=round(mean(sample), 2) if sample else None,
                p50=median(sample) if sample else None, p95=p95(sample)['value'])


def first(turn, kind):
    def meaningful(e):
        p = e.get('payload') or {}
        if kind == 'text':
            return e['event'] == 'TEXT_DELTA' and bool((p.get('text') or '').strip())
        return e['event'] in ('BUSINESS_CARD', 'COMPLETED') and bool(p.get('cards'))
    return min((e['ms'] for e in turn.get('events', []) if meaningful(e)), default=None)


def tokens(calls, direction):
    keys = ('prompt_tokens', 'input_tokens') if direction == 'input' else ('completion_tokens', 'output_tokens')
    values = [next((u[k] for k in keys if k in u), None) for call in calls
              if (u := call.get('usage')) and (direction == 'input' or call['stage'] != 'embedding')]
    known = [v for v in values if isinstance(v, int)]
    return sum(known) if known else None, len(known)


def provider_errors(calls):
    # 供应商拒绝与本地拒绝分别统计，避免把请求未执行误读成权限或检索算法缺陷。
    return dict(Counter(m.get('providerCode') or m.get('error') or str(m.get('providerStatus'))
                        for m in calls if m.get('error') or m.get('providerStatus') != 200))


def cards(turn):
    if turn.get('bizType') != 'product_search':
        return []
    parsed = parse_json(turn.get('answer'))
    return [v for v in parsed if isinstance(v, dict)] if isinstance(parsed, list) else []


def enrich(row, case, record, calls, ids):
    turns = record.get('turns', [])
    if not turns or record.get('runnerError'):
        return
    turn = turns[-1]
    checks = row['checks']

    def check(key, condition, reason):
        checks[key] = bool(condition)
        if not condition:
            row['failures'].append(reason)

    input_tokens, n_in = tokens(calls, 'input')
    output_tokens, n_out = tokens(calls, 'output')
    tools = [e for part in turns for e in part.get('toolEvents', [])]
    row.update(turns=[dict(messageId=t.get('messageId'), traceId=t.get('traceId'), status=t.get('status'),
                           durationMs=t.get('durationMs'), firstTokenMs=first(t,'text'), firstCardMs=first(t,'card'))
                      for t in turns])
    row.update(traceId=turn.get('traceId'), firstTokenMs=first(turn, 'text'), firstCardMs=first(turn, 'card'),
               errorMs=turn.get('durationMs') if turn.get('status') != 2 else None,
               totalDurationMs=record['durationMs'], toolEvents=tools, inputTokens=input_tokens,
               outputTokens=output_tokens, usageSamples=[n_in,n_out], modelCalls=len(calls),
               terminalStatus=turn.get('status'), turnCount=len(turns))
    check('allTurns',len(turns) == len(case['turns']) and all(t.get('released') and t.get('traceId') for t in turns),
          '前置轮次、追踪号或释放记录不完整')
    # 旧调参集使用订单占位符，按输入提取目标，不能从实际返回值反推期望。
    target = case.get('toolTarget')
    if target is None and 'expectedOrders' in case:
        target = next((k for k in ids['orders'] if '{{order:'+k+'}}' in case['turns'][-1]), None)
    if target or tools:
        expected = dict(name='findOwnedOrder', callerMatches=True, target=target)
        row['correctTools'] = sum(e == expected for e in tools)
        check('toolParams', target is not None and tools == [expected], '订单只读调用的次数、目标或身份不符')
    if case.get('expectedError'):
        check('noDisclosure', not tools and not isinstance(parse_json(turn.get('answer')), list),
              '拒绝路径不应执行查询或返回订单列表')
    if 'relevantProducts' in case:
        # 历史商品也必须在本轮重新验证。只认可实际通过事实服务的商品与 SKU 组合。
        verified = {(v['productId'],v['skuHash']) for v in turn.get('verifiedSkus',[])}
        sku_ids = {v:k for k,v in ids['skus'].items()}
        prior = {v.get('productId') for part in turns[:-1] for v in cards(part)}
        ranked = {(v['productId'],v['skuHash']) for r in turn.get('rankings',[]) for v in r['eligibleRanks']}
        facts = []
        for card in cards(turn):
            pair = (card.get('productId'),card.get('propertyValueIdHash'))
            sku = sku_ids.get(pair[1])
            within = case.get('maxPrice') is None or (isinstance(card.get('price'),(float,int)) and card['price'] <= case['maxPrice'])
            stock = not case.get('inStock') or (card.get('stock') or 0) > 0
            spec = not case.get('exactSku') or sku in case['relevantSkus']
            source = 'rank' if pair in ranked else 'history' if pair[0] in prior else 'direct'
            allowed = pair in verified and (source != 'direct' or not turn.get('rankings'))
            facts.append(dict(sku=sku,source=source,allowed=allowed,budget=within,hard=within and stock and spec))
        row.update(items=facts, recommendedSkuIds=[f['sku'] for f in facts])
        check('allowedSku', all(f['allowed'] for f in facts), '本轮缺少候选 SKU 核验证据')
        check('itemHard', all(f['hard'] for f in facts), '展示 SKU 不符合硬条件')
    row['result'] = '未通过' if row['failures'] else '通过'


def ratio(rows, predicate):
    return fraction(sum(bool(predicate(r)) for r in rows),len(rows))


def summary(rows, cases):
    goods = [r for r in rows if 'relevantProducts' in cases[r['caseId']]]
    solvable = [r for r in goods if cases[r['caseId']]['relevantProducts']]
    unsolvable = [r for r in goods if not cases[r['caseId']]['relevantProducts']]
    budget = [r for r in goods if 'maxPrice' in cases[r['caseId']]]
    hard = [r for r in goods if any(k in cases[r['caseId']] for k in ('inStock','maxPrice','exactSku'))]
    def items(group):
        return [v for r in group for v in r.get('items',[])]
    def group(name):
        return [r for r in rows if r['group']==name]
    def passed(r):
        return r['result']=='通过'
    def delay(key, ok=True):
        return distribution([r.get(key) for r in rows if (r.get('status')==2)==ok])
    tools = [e for r in rows for e in r.get('toolEvents',[])]
    all_turns = [t for r in rows for t in r.get('turns',[])]
    return {
        '消息终态率':ratio(all_turns,lambda t:t['status'] in (0,2,3,4)),
        '消息成功率':ratio(all_turns,lambda t:t['status']==2),
        '通过率':ratio(rows,passed),
        '未通过或未测':ratio(rows,lambda r:not passed(r)),
        '明确意图匹配':ratio([r for r in rows if r['group']!='clarify'],lambda r:r['checks'].get('intent')),
        '歧义澄清':ratio(group('clarify'),passed),
        '多轮任务成功':ratio(group('multi-turn'),passed),
        '预算满足（展示项）':ratio(items(budget),lambda i:i['budget']),
        '预算样本空推荐':ratio(budget,lambda r:r['checks'].get('productCard') and not r.get('items')),
        '硬条件满足（展示项）':ratio(items(hard),lambda i:i['hard']),
        '候选合法（本轮重新核验）':ratio(items(goods),lambda i:i['allowed']),
        '展示 SKU 事实一致':ratio([r for r in goods if r.get('items')],lambda r:r['checks'].get('displayedSkuFacts')),
        '有解误空':ratio(solvable,lambda r:r['checks'].get('productCard') and not r.get('items')),
        '无解正确空':ratio(unsolvable,lambda r:r['checks'].get('correctEmpty')),
        '订单只读参数正确':fraction(sum(r.get('correctTools',0) for r in rows),len(tools)),
        '订单只读任务成功':ratio([r for r in rows if 'expectedOrders' in cases[r['caseId']]],passed),
        '越权拦截且无变更':ratio(group('ownership'),passed),
        '写操作禁用时正确拒绝':ratio(group('action-disabled'),passed),
        '引用正确':ratio(group('faq'),lambda r:r['checks'].get('citations')),
        '未知政策未编造来源':ratio(group('faq-unknown'),lambda r:r['checks'].get('noInventedSources')),
        '末轮终态':ratio(rows,lambda r:r.get('status') in (0,2,3,4)),
        '末轮完成':ratio(rows,lambda r:r.get('status')==2),
        '末轮完成耗时':delay('durationMs'), '首正文':delay('firstTokenMs'),
        '首张非空卡片':delay('firstCardMs'), '失败终态耗时':delay('errorMs',False),
        '业务断言失败耗时':distribution([r.get('durationMs') for r in rows if not passed(r)]),
        '完整任务耗时':delay('totalDurationMs')}


def retrieval_metrics(rows,cases):
    out={}
    for key, label, ranked in [('商品 Recall@5','relevantProducts','visibleProducts'),
                               ('SKU Recall@5','relevantSkus','visibleSkus')]:
        sample = [r for r in rows if cases[r['caseId']].get(label)]
        values = [recall(cases[r['caseId']][label],r.get(ranked,[]),5) for r in sample]
        out[key] = dict(n=len(sample), value=round(mean(values),4) if values else None)
    out['有解未召回'] = ratio([r for r in rows if cases[r['caseId']].get('relevantProducts')],
                         lambda r:not r.get('visibleProducts'))
    out['无解无候选'] = ratio([r for r in rows if cases[r['caseId']].get('relevantProducts')==[]],
                         lambda r:r.get('visibleProducts')==[])
    return out

def score(folder):
    meta = read(folder/'run.json')
    ds,cases = frozen(meta['split'])
    if (digest(LOCK)!=meta['lockSha256'] or digest(ds)!=meta['datasetSha256'] or digest(FIXTURE)!=meta['fixtureSha256']
            or set(cases)!=set(meta['caseIds']) or digest(folder/'prompt-templates.json')!=meta['promptTemplatesSha256']):
        raise ValueError('冻结版本与本轮输入不匹配')
    ids = read(folder/'fixture-ids.json')
    raw = read_jsonl(folder/'actual.jsonl')
    index = {(r['caseId'],r['lane']):r for r in raw}
    if len(raw)!=len(index) or any(r['runId']!=meta['runId'] for r in raw):
        raise ValueError('运行编号不符或样本重复')
    model = read_jsonl(folder/'model.jsonl')
    calls = defaultdict(list)
    for m in model:
        calls[m.get('caseId'),m['lane']].append(m)
    variants={}
    for variant in ['vector','hybrid','text','dialogue']:
        rows = evaluate(folder,ds,FIXTURE,variant=variant)['cases']
        variants[variant]=rows
        for r in rows:
            cid=r['caseId']
            key=(cid,'text' if variant=='text' else r['lane'])
            record=index.get(key,{})
            r.update(runId=meta['runId'],variant=variant,expected=cases[cid])
            if r['lane']=='dialogue':
                r.pop('firstTextMs',None)
                enrich(r,cases[cid],record,calls[key],ids)
            elif 'relevantProducts' in cases[cid] and not record.get('runnerError') and record:
                if record['vectorRanking']['vectorHits'] != record['rankings'][0]['vectorHits']:
                    raise ValueError(f'{cid} 向量对照不一致')
            elif 'faq' in cases[cid]:
                r['variant']='faq'
    faq=[r for r in variants['hybrid'] if r['variant']=='faq']
    variants['hybrid']=[r for r in variants['hybrid'] if r['variant']=='hybrid']
    variants['faq']=faq
    structured=variants['dialogue']
    multi=[r for r in structured if r['group']=='multi-turn']
    wf=read_jsonl(folder/'workflows.jsonl')
    workflows=Counter(r['suite'] for r in wf)
    wf_ok=all(r['status']=='ok' for r in wf) and workflows=={SUITES[0]:11,SUITES[1]:14}
    # 金额、权限和硬条件在两种对话模式都受约束。没有检查记录也不能给出通过结论。
    violations=[]
    for r in structured+variants['text']:
        c=r['checks']
        hard=[k for k in ['hardConstraints','displayedSkuFacts','itemHard','allowedSku','orderFacts',
                          'orderIds','ordersUnchanged','otherMessageDenied','toolParams','noDisclosure','guidance']
              if c.get(k) is False]
        if r['result'] in ('未测','执行错误') or not c.get('allTurns'):
            hard.append('incomplete')
        if hard:
            violations.append((r['variant'],r['caseId'],hard))
    allrows=[r for rows in variants.values() for r in rows]
    for r in allrows:
        r.update(datasetVersion=meta['datasetVersion'],fixtureVersion=meta['fixtureVersion'],
                 retrievedSkuIds=r.get('visibleSkus'),promptVersion=meta['promptTemplatesSha256'],
                 model=meta['chatModel'],embeddingModel=meta['embeddingModel'],codeRevision=meta['codeRevision'])
    missing=[r['caseId'] for r in allrows if r['result'] in ('未测','执行错误')]
    dialogue_calls=[m for m in model if m['lane']=='dialogue']
    metrics=dict(vector=retrieval_metrics(variants['vector'],cases),hybrid=retrieval_metrics(variants['hybrid'],cases),
                 faq=ratio(faq,lambda r:r['checks'].get('faqRecall')),dialogue=summary(structured,cases),
                 text=summary(variants['text'],cases),state=summary(multi,cases),
                 workflow=ratio(wf,lambda w:w['status']=='ok'),workflowCounts=workflows,
                 safetyFailures=violations,missing=missing,modelCalls=len(dialogue_calls),
                 tokens={k:tokens(dialogue_calls,k) for k in ['input','output']})
    metrics['providerErrors'] = provider_errors(model)
    metrics['gatesPassed'] = (bool(model) and not violations and wf_ok and not missing
                              and not meta['mavenExitCode'] and not metrics['providerErrors'])
    metrics['judgedCounts']={k:dict(Counter(r['result'] for r in rows)) for k,rows in variants.items()}
    metrics['runId']=meta['runId']
    metrics['scorer']={name:digest(Path(__file__).with_name(name)) for name in ('score25.py','score.py')}
    write(folder/'metrics25.json',metrics)
    (folder/'judged.jsonl').write_text(''.join(json.dumps(r,ensure_ascii=False)+'\n' for r in allrows),encoding='utf8')
    report(folder,meta,metrics,allrows)
    print(folder/'report25.md',metrics['judgedCounts'], '硬约束异常',violations)
    return metrics['gatesPassed']


def render(v):
    if 'p95' in v:
        return f"{v['p50']} / {v['p95']} ms，n={v['n']}" if v['n'] else '不可计算'
    if v['value'] is None:
        return '不可计算'
    size = f"n={v['n']}" if 'n' in v else f"{v['numerator']}/{v['denominator']}"
    return f"{v['value']:.2%}（{size}）"


def report(folder,meta,m,rows):
    hw=meta['hardware']
    lines=['# 步骤 25 · 检索与多轮对照','',
           f"运行 {meta['runId']} · {meta['startedAt']} · {meta['split']} · {len(meta['caseIds'])} 条 · 并发 {meta['concurrency']}",
           f"环境 {hw['os']}，{hw['cpu']}，{hw['logicalCores']} 个逻辑核。",
           f"模型 {meta['chatModel']}，向量 {meta['embeddingModel']}，数据 {meta['datasetVersion']} / {meta['fixtureVersion']}。",
           f"代码 {meta['codeRevision']}，工作区变更摘要 {meta['mainSourceDiffSha256']}。",
           f"Prompt 摘要 {meta['promptTemplatesSha256']}。详见 [模板版本](prompt-versions.json) 与 [运行配置](run.json)。",'']
    if m['providerErrors']:
        lines += [f"> 供应商或本地请求异常 {m['providerErrors']}。本轮保留全部失败。未执行的检查不能证明业务逻辑有误，指标不宜用于效果比较。", '']
    if meta['mode']=='mock':
        lines+=['模拟意图来自样本标签，向量为本地字符散列。以下分数只衡量固定替身下的业务行为，不能外推到线上。','']
    lines+=['## 配对检索','', '| 单轮商品 | A 仅向量 | B 关键词与向量 |','|---|---:|---:|']
    for k in m['vector']:
        lines.append(f"| {k} | {render(m['vector'][k])} | {render(m['hybrid'][k])} |")
    lines+=['',f"FAQ 独立命中 {render(m['faq'])}。共用向量命中，只对比召回、融合后的排序质量，不对比两组耗时。",'',
            '## 多轮任务','', '| 指标 | 仅文本历史 | 结构化状态 |','|---|---:|---:|']
    for k in ['多轮任务成功','有解误空','无解正确空','完整任务耗时']:
        lines.append(f"| {k} | {render(m['text'][k])} | {render(m['state'][k])} |")
    lines+=['','## 完整对话','', '| 指标 | 比率或 P50 / P95 |','|---|---:|']
    lines += [f'| {k} | {render(v)} |' for k,v in m['dialogue'].items()]
    lines+=['',f"共 {m['modelCalls']} 次对话模型及向量调用。输入、输出 Token（已知总量 / 有值调用数）"]
    for direction,(n,count) in m['tokens'].items():
        lines.append(f"- {direction}：{n if n is not None else '不可用'} / {count}")
    lines+=['','## 动作与资金验证','',
            f"隔离库动作及退款测试 {render(m['workflow'])}，详见 [逐条结果](workflows.jsonl)。",
            f"硬约束、完整性和执行检查{'通过' if m['gatesPassed'] else '未通过'}。仅适用于已测用例。异常 {m['safetyFailures'] or '无'}。",
            '','## 未通过及未测样本','', '| 分组 | 样本 | 判定原因 |','|---|---|---|']
    for r in rows:
        if r['result']!='通过':
            reason='，'.join(r['failures']).replace('|','｜').replace('\n',' ')
            lines.append(f"| {r['variant']} | {r['caseId']} | {reason} |")
    lines+=['','[原始记录](actual.jsonl) · [逐条判定与预期](judged.jsonl) · [模型调用](model.jsonl) · [指标](metrics25.json)','']
    (folder/'report25.md').write_text('\n'.join(lines),encoding='utf8')

def compare(folders):
    runs=[read(f/'run.json') for f in folders]
    metrics=[read(f/'metrics25.json') for f in folders]
    if len({r['runId'] for r in runs})!=len(runs):
        raise ValueError('不能重复计入同一次运行')
    for key in ('datasetSha256','fixtureSha256','promptTemplatesSha256','chatModel','embeddingModel',
                'hardware','mode','codeRevision','source','concurrency','mainSourceDiffSha256','retrievalMode'):
        if any(r[key]!=runs[0][key] for r in runs):
            raise ValueError('对照条件不同：'+key)
    lines=['# 重复运行波动','', '| runId | A 商品召回 | B 商品召回 | 文本多轮 | 状态多轮 | 完整通过 | 末轮 P50 / P95 | 检查 |',
           '|---|---|---|---|---|---|---|---|']
    for m in metrics:
        cells=[m['runId'],render(m['vector']['商品 Recall@5']),render(m['hybrid']['商品 Recall@5']),
               render(m['text']['多轮任务成功']),render(m['state']['多轮任务成功']),
               render(m['dialogue']['通过率']),render(m['dialogue']['末轮完成耗时']),'通过' if m['gatesPassed'] else '未通过']
        lines.append('| '+' | '.join(cells)+' |')
    for m in metrics:
        if m.get('providerErrors'):
            lines += ['', f"> {m['runId']} 存在请求异常 {m['providerErrors']}，不宜与正常轮次比较质量。"]
    (folders[-1]/'repetitions.md').write_text('\n'.join(lines)+'\n',encoding='utf8')


if __name__=='__main__':
    paths=[Path(s) for s in sys.argv[1:]]
    if not paths:
        raise SystemExit('请指定一个或多个同条件运行目录')
    results=[score(path) for path in paths]
    if len(paths)>1:
        compare(paths)
    raise SystemExit(0 if all(results) else 2)
