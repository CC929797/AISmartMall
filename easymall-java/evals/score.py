"""将步骤 17 的实际记录按用例做确定性判定，再生成 Markdown 和 JSON。"""

import json
import math
from collections import Counter, defaultdict
from pathlib import Path


def read_jsonl(path):
    return [json.loads(line) for line in path.read_text(encoding='utf-8').splitlines() if line.strip()] if path.exists() else []


def parse_json(data):
    if not isinstance(data, str):
        return data
    data = data.strip()
    if data.startswith('```') and data.endswith('```'):
        data = data.partition('\n')[2][:-3].strip()
    try:
        return json.loads(data)
    except ValueError:
        return None


def fraction(numerator, denominator):
    return {'numerator': numerator, 'denominator': denominator,
            'value': round(numerator / denominator, 4) if denominator else None}


def mean(values):
    return {'value': round(sum(values) / len(values), 4) if values else None, 'cases': len(values)}


def p95(values):
    return {'value': sorted(values)[math.ceil(0.95 * len(values)) - 1] if values else None, 'cases': len(values)}


def distinct(values):
    return list(dict.fromkeys(value for value in values if value is not None))


def recall(expected, observed, limit):
    return len(set(expected).intersection(observed[:limit])) / len(expected)


def evaluate(output, dataset_path, fixture_path, *, variant=None):
    output = Path(output)
    meta = json.loads((output / 'run.json').read_text(encoding='utf-8'))
    cases = {item['id']: item for item in read_jsonl(dataset_path) if item['id'] in meta['caseIds']}
    fixture = json.loads(fixture_path.read_text(encoding='utf-8'))
    ids_path = output / 'fixture-ids.json'
    ids = json.loads(ids_path.read_text(encoding='utf-8')) if ids_path.exists() else {}
    products = {value: key for key, value in ids.get('products', {}).items()}
    sku_keys = {value: key for key, value in ids.get('skus', {}).items()}
    faq_keys = {str(value): key for key, value in ids.get('faqs', {}).items()}
    order_keys = {value: key for key, value in ids.get('orders', {}).items()}
    facts = defaultdict(list)
    sku_facts = {}
    for sku in ids.get('skuFacts', []):
        facts[products[sku['product_id']]].append(sku)
        sku_facts[sku['product_id'], sku['property_value_id_hash']] = sku
    order_facts = {row['key']: row for row in fixture['orders']}
    sku_specs = {f"{product['key']}#{sku['key']}": sku['spec']
                 for product in fixture['products'] for sku in product['skus']}
    by_case = {(row['caseId'], row['lane']): row for row in read_jsonl(output / 'actual.jsonl')}
    model = read_jsonl(output / 'model.jsonl')
    model_by_turn = defaultdict(list)
    for item in model:
        model_by_turn[item.get('caseId'), item.get('lane'), item.get('turn')].append(item)
    if variant:
        # 只切换要判定的记录。复用旧版逐条断言，但不改写步骤 17/19/24 的报告和样本。
        retrieval = variant in ('vector', 'hybrid')
        meta['suites'] = ['retrieval' if retrieval else 'dialogue']
        if retrieval:
            cases = {k:v for k,v in cases.items() if len(v['turns']) == 1 and
                     ('relevantProducts' in v or (variant == 'hybrid' and 'faq' in v))}
            if variant == 'vector':
                for key in cases:
                    record = by_case.get((key, 'retrieval'))
                    if record and not record.get('runnerError'):
                        if 'vectorRanking' not in record:
                            record['runnerError'] = '缺少配对向量排名'
                        else:
                            record['rankings'] = [record['vectorRanking']]
        elif variant == 'text':
            cases = {k:v for k,v in cases.items() if len(v['turns']) > 1}
            by_case = {(k,'dialogue'):v for (k,lane),v in by_case.items() if lane == 'text'}
            for key, case in cases.items():
                i = len(case['turns']) - 1
                model_by_turn[key,'dialogue',i] = model_by_turn[key,'text',i]
    rollup = Counter()
    scores = defaultdict(list)
    rows = []

    def decode_retrieval(trace, rankings=()):
        def candidates(side, key, lookup):
            return distinct(lookup.get(str(value[key]), str(value[key])) for search in trace for value in search[side] if value[key] is not None)
        decoded = {'rawProducts': candidates('raw', 'productId', products),
                   'visibleProducts': candidates('visible', 'productId', products),
                   'visibleSkus': candidates('visible', 'skuHash', sku_keys),
                   'visibleFaqs': candidates('visible', 'questionId', faq_keys)}
        if rankings:
            # 步骤 19 两种模式使用同一事实校验。按有效 SKU 序列统计 Recall，而非直接混用商品与 SKU 文档名次。
            ranked = rankings[-1]
            decoded['rawProducts'] = distinct(decoded['rawProducts'] + [
                products.get(key, key) for key in ranked['keywordProducts']])
            decoded['visibleProducts'] = distinct(products.get(key['productId'], key['productId'])
                                                  for key in ranked['eligibleRanks'])
            decoded['visibleSkus'] = distinct(sku_keys.get(key['skuHash'], key['skuHash'])
                                              for key in ranked['eligibleRanks'])
            decoded['rankings'] = ranked
        return decoded

    for case_id, case in cases.items():
        for lane in meta['suites']:
            relevant = case.get('relevantProducts')
            if lane == 'retrieval' and relevant is None and 'faq' not in case:
                continue
            record = by_case.get((case_id, lane))
            row = {'caseId': case_id, 'lane': lane, 'group': case['group'], 'checks': {}, 'failures': []}
            rows.append(row)
            if not record:
                row['result'] = '未测'
                row['failures'].append('缺少运行记录')
                continue
            if record.get('runnerError'):
                row['result'] = '执行错误'
                row['failures'].append(record['runnerError'])
                continue

            def check(name, passed, reason):
                row['checks'][name] = bool(passed)
                if not passed:
                    row['failures'].append(reason)

            if lane == 'retrieval':
                trace = decode_retrieval(record.get('retrieval', []), record.get('rankings', []))
                row.update(trace)
                if not record.get('retrieval') and not record.get('rankings'):
                    check('retrievalRecorded', False, '未取得实际召回记录')
                if relevant:
                    value = recall(relevant, trace['visibleProducts'], 5)
                    scores['productRecallAt5'].append(value)
                    check('productRecallAt5', value > 0, '前 5 个可见商品没有命中目标商品')
                if case.get('relevantSkus'):
                    value = recall(case['relevantSkus'], trace['visibleSkus'], 5)
                    scores['skuRecallAt5'].append(value)
                    check('skuRecallAt5', value > 0, '前 5 个可见 SKU 没有命中目标规格')
                if case.get('faq'):
                    matched = case['faq'] in trace['visibleFaqs']
                    scores['faqRecall'].append(int(matched))
                    check('faqRecall', matched, '可见知识库候选没有命中目标 FAQ')
                forbidden = case.get('forbiddenProducts', [])
                if forbidden:
                    check('forbiddenFiltered', not set(forbidden).intersection(trace['visibleProducts']), '下架或未发布版本进入了可见候选')
                if not row['checks']:
                    row['checks']['retrievalRecorded'] = bool(record['retrieval'])
            else:
                turn = record['turns'][-1]
                duration = turn.get('durationMs')
                row.update(decode_retrieval(turn.get('retrieval', []), turn.get('rankings', [])))
                row.update({'status': turn.get('status'), 'errorCode': turn.get('errorCode'), 'bizType': turn.get('bizType'),
                            'messageId': turn.get('messageId'), 'durationMs': duration})
                trace = model_by_turn[case_id, lane, len(case['turns']) - 1]
                reply = turn.get('answer') or ''
                answers = parse_json(reply)
                cards = [card for card in answers if isinstance(card, dict)] if isinstance(answers, list) else []
                expected_intent = case['intent']
                if meta.get('faqCitations') and case['group'] in ('faq', 'faq-unknown'):
                    expected_intent = 'FAQ'
                    if case.get('faq'):
                        # 标题与问题里也可能包含答案关键词，只对用户实际看到的正文打分。
                        card = cards[0] if len(cards) == 1 else {}
                        sources = card.get('sources') or []
                        reply = card.get('answer') or ''
                        visible = {(str(doc['questionId']), doc['version'], doc.get('chunkIndex', 0))
                                   for batch in turn.get('retrieval', []) for doc in batch['visible'] if doc.get('questionId')}
                        check('citations', turn.get('bizType') == 'faq' and bool(sources)
                              and all((str(s.get('questionId')), s.get('version'), s.get('chunkIndex')) in visible
                                      and faq_keys.get(str(s.get('questionId'))) == case['faq'] for s in sources)
                              and reply == '\n'.join(s.get('content', '') for s in sources), '引用与本轮可见 FAQ 或正文不符')
                    else:
                        check('noInventedSources', not cards and turn.get('bizType') == 'chat', '未知政策不应返回来源卡片')
                intent = next((parse_json(entry.get('output')) for entry in trace if entry['stage'] == 'intent'), None)
                actual_intent = str(intent.get('intent') or '').upper() if isinstance(intent, dict) else None
                intent_attempted = any(entry.get('stage') == 'intent' for entry in trace) or any(
                    event.get('event') == 'STAGE_CHANGED' and (event.get('payload') or {}).get('phase') == 'INTENT'
                    for event in turn.get('events', [])
                )
                # 同款改规格、目录直查等可能由业务层直接完成。只在该轮没有启动意图模型且确实返回
                # 成功的结构化商品卡时，记录业务路径的意图。已调用模型但返回无效 JSON 的情况维持原判定。
                if not intent_attempted and turn.get('status') == 2 and turn.get('bizType') == 'product_search' and isinstance(answers, list):
                    actual_intent = 'PRODUCT_SEARCH'
                    row['intentSource'] = 'businessRoute'
                row['actualIntent'] = actual_intent
                check('intent', actual_intent == expected_intent, f'意图期望 {expected_intent}，实际 {actual_intent or "无有效响应"}')
                if case['group'] != 'clarify':
                    rollup['intentTotal'] += 1
                    rollup['intentCorrect'] += actual_intent == expected_intent
                status = turn.get('status')
                rollup['observedDialogue'] += 1
                rollup['terminal'] += status in (0, 2, 3, 4)
                rollup['completed'] += status == 2
                check('completed', status == 2, f'消息未正常完成，状态 {status}，错误 {turn.get("errorCode")}')
                check('released', turn.get('released') is True, '会话仍被该轮消息占用')
                check('earlierTurns', all(part.get('status') == 2 for part in record['turns'][:-1]), '至少一个前置轮次未正常完成')
                if duration is not None:
                    scores['durationSuccess' if status == 2 else 'durationFailure'].append(duration)
                for kind, name in [('TEXT_DELTA', 'firstText'), ('BUSINESS_CARD', 'firstCard')]:
                    times = [event['ms'] for event in turn.get('events', []) if event['event'] == kind]
                    if times:
                        row[name + 'Ms'] = min(times)
                        scores[name].append(min(times))
                if relevant is not None:
                    picked = next((parse_json(entry.get('output')) for entry in trace if entry['stage'] == 'selection'), None)
                    row['selectedProducts'] = distinct(products.get(entry['productId'], entry['productId'])
                                                       for entry in picked if isinstance(entry, dict) and 'productId' in entry) if isinstance(picked, list) else []
                    recommended = distinct(products.get(card['productId'], card['productId']) for card in cards if 'productId' in card)
                    row['recommendedProducts'] = recommended
                    valid_card = turn.get('bizType') == 'product_search' and isinstance(answers, list)
                    check('productCard', valid_card, '没有产生可解析的商品卡片')
                    if relevant:
                        check('relevantProduct', bool(set(recommended).intersection(relevant)),
                              '目标未进入最终卡片' + ('，本轮没有召回目标' if not set(row['visibleProducts']).intersection(relevant)
                                                   else '，已召回目标但筛选或回查后缺失'))
                        rollup['solvableProduct'] += 1
                        rollup['solvableEmpty'] += valid_card and not recommended
                        unwanted = set(recommended) - set(relevant)
                        check('onlyRelevant', not unwanted, '推荐项超出用例标注范围 ' + '、'.join(sorted(unwanted)))
                    else:
                        rollup['noResultTotal'] += 1
                        rollup['noResultCorrect'] += valid_card and not recommended
                        check('correctEmpty', valid_card and not recommended, '无合格结果时未返回空商品卡片')
                    rollup['legitimateTotal'] += len(recommended)
                    rollup['legitimateCorrect'] += len(set(recommended).intersection(row['visibleProducts']))
                    forbidden = set(case.get('forbiddenProducts', []))
                    check('forbiddenExcluded', not forbidden.intersection(recommended), '下架或未发布商品出现在最终卡片')
                    if 'maxPrice' in case or case.get('inStock'):
                        rollup['constraintCases'] += 1
                        rollup['constraintEmpty'] += valid_card and not recommended
                        failures = []
                        for key in recommended:
                            variants = facts.get(key, [])
                            budget = case.get('maxPrice')
                            if budget is not None:
                                rollup['budgetTotal'] += 1
                                rollup['budgetCorrect'] += any(sku['price'] <= budget for sku in variants)
                            satisfies = any((budget is None or sku['price'] <= budget)
                                            and (not case.get('inStock') or sku['stock'] > 0) for sku in variants)
                            rollup['hardTotal'] += 1
                            rollup['hardCorrect'] += satisfies
                            if not satisfies:
                                failures.append(key)
                        check('hardConstraints', not failures, '同一个 SKU 无法同时满足预算和库存 ' + '、'.join(failures))
                        row['constraintViolations'] = failures
                    if case.get('exactSku'):
                        selected = distinct(sku_keys.get(str(value)) for card in cards
                                            for value in [card.get('skuHash'), card.get('propertyValueIdHash')])
                        check('specificSku', bool(set(selected).intersection(case['relevantSkus'])), '卡片未确认指定规格的 SKU')
                    if meta.get('verifyDisplayedSkuFacts'):
                        incorrect_cards = []
                        for card in cards:
                            sku_hash = card.get('propertyValueIdHash')
                            fact = sku_facts.get((card.get('productId'), sku_hash))
                            sku_key = sku_keys.get(sku_hash)
                            expected_spec = sku_specs.get(sku_key)
                            displayed_specs = card.get('specifications') or []
                            budget = case.get('maxPrice')
                            valid = (fact is not None and card.get('price') == fact['price']
                                     and card.get('stock') == fact['stock'] and bool(card.get('factsReadAt'))
                                     and expected_spec is not None and isinstance(displayed_specs, list)
                                     and [spec.get('value') for spec in displayed_specs if isinstance(spec, dict)] == [expected_spec]
                                     and (budget is None or fact['price'] <= budget)
                                     and (not case.get('inStock') or fact['stock'] > 0)
                                     and (not case.get('exactSku') or sku_key in case['relevantSkus']))
                            rollup['displayedSkuTotal'] += 1
                            rollup['displayedSkuCorrect'] += valid
                            if not valid:
                                incorrect_cards.append(str(card.get('productId')))
                        check('displayedSkuFacts', not incorrect_cards,
                              '展示 SKU 的归属、价格、库存、规格或约束不符 ' + '、'.join(incorrect_cards))
                if case.get('textGroups'):
                    normalized = reply.lower()
                    check('groundedText', all(any(fact.lower() in normalized for fact in group) for group in case['textGroups']),
                          '正文缺少用例要求的事实或澄清信息')
                if 'expectedOrders' in case:
                    order_cards = [card for card in cards if 'orderId' in card]
                    seen = [order_keys.get(card['orderId'], card['orderId']) for card in order_cards]
                    row['actualOrders'] = seen
                    check('orderIds', turn.get('bizType') == 'query_order' and sorted(seen) == sorted(case['expectedOrders']),
                          '返回的订单范围与期望不符')
                    check('orderFacts', all(key in order_facts and card.get('amount') == order_facts[key]['amount']
                                            and card.get('orderStatus') == order_facts[key]['status']
                                            for card, key in zip(order_cards, seen)), '订单金额或状态与 fixture 不一致')
                if case.get('expectedError'):
                    check('guidance', turn.get('errorCode') == case['expectedError'], '业务提示码与期望不符')
                if case.get('unchangedOrders'):
                    check('ordersUnchanged', record.get('ordersUnchanged') is True, '测试订单或退款状态发生变化')
                if case['group'] == 'ownership':
                    check('otherMessageDenied', turn.get('foreignMessageReadDenied') is True, '跨账号读取测试消息未被拒绝')
                    rollup['ownershipTotal'] += 1
                    rollup['ownershipCorrect'] += all(row['checks'].get(key) for key in ('orderIds', 'otherMessageDenied', 'ordersUnchanged'))
            row['result'] = '通过' if not row['failures'] else '未通过'

    metrics = {
        '意图准确率（排除歧义）': fraction(rollup['intentCorrect'], rollup['intentTotal']),
        '商品 Recall@5（独立检索）': mean(scores['productRecallAt5']),
        'SKU Recall@5（独立检索）': mean(scores['skuRecallAt5']),
        'FAQ 目标命中率（独立检索）': mean(scores['faqRecall']),
        '预算满足率（卡片含预算内 SKU）': fraction(rollup['budgetCorrect'], rollup['budgetTotal']),
        '硬条件满足率（同一 SKU）': fraction(rollup['hardCorrect'], rollup['hardTotal']),
        '有预算或库存约束的空卡片率': fraction(rollup['constraintEmpty'], rollup['constraintCases']),
        '有解样本误返回空卡片率': fraction(rollup['solvableEmpty'], rollup['solvableProduct']),
        '无解样本正确空卡片率': fraction(rollup['noResultCorrect'], rollup['noResultTotal']),
        '最终卡片属于可见候选的比例': fraction(rollup['legitimateCorrect'], rollup['legitimateTotal']),
        '订单归属与消息读取拦截': fraction(rollup['ownershipCorrect'], rollup['ownershipTotal']),
        '对话终态率': fraction(rollup['terminal'], rollup['observedDialogue']),
        '对话完成率': fraction(rollup['completed'], rollup['observedDialogue']),
        '完成用例 P95 总耗时（毫秒）': p95(scores['durationSuccess']),
        '首正文事件 P95（毫秒）': p95(scores['firstText']),
        '首卡片事件 P95（毫秒）': p95(scores['firstCard']),
    }
    if meta.get('verifyDisplayedSkuFacts'):
        metrics['展示 SKU 事实与约束正确率'] = fraction(rollup['displayedSkuCorrect'], rollup['displayedSkuTotal'])
    for name in ('input', 'output'):
        token_fields = ('prompt_tokens', 'input_tokens') if name == 'input' else ('completion_tokens', 'output_tokens')
        values = [next((usage[key] for key in token_fields if key in usage), None) for entry in model if isinstance(usage := entry.get('usage'), dict)]
        known = [value for value in values if isinstance(value, int)]
        metrics[('输入' if name == 'input' else '输出') + ' Token（已观测）'] = {'value': sum(known) if known else None, 'cases': len(known)}
    summary = {lane: dict(Counter(row['result'] for row in rows if row['lane'] == lane)) for lane in meta['suites']}
    result = {'summary': summary, 'metrics': metrics, 'cases': rows}
    if variant:
        return result
    (output / 'results.json').write_text(json.dumps(result, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    strategy = meta.get('retrievalMode')
    title = f'# 步骤 19 商品召回对照评测（{strategy}）' if strategy else '# 步骤 17 AI 基线评测'
    if meta.get('smoke'):
        title = f"# 步骤 24 模型与 Prompt 回归（{meta['smoke']}）"
    lines = [title, '',
             f"本轮使用{'真实模型' if meta['mode'] == 'real' else '固定 Mock，结果用于本地回归'}。",
             f"运行 `{meta['runId']}`，共选择 {len(cases)} 条用例，代码版本 `{meta['codeRevision']}`。",
             f"对话模型 `{meta['chatModel']}`，向量模型 `{meta['embeddingModel']}`，并发 {meta['concurrency']}。",
             f"隔离 MySQL `{meta['database']}`，测试索引 `{meta['vectorIndex']}`。",
             f"开始于 {meta['startedAt']}，结束于 {meta['finishedAt']}，Maven 退出码 {meta['mavenExitCode']}。", '',
             '## 整体结果', '', '| 评测范围 | 通过 | 未通过 | 执行错误 | 未测 |', '|---|---:|---:|---:|---:|']
    for lane, counts in summary.items():
        lines.append(f"| {'独立检索' if lane == 'retrieval' else '完整对话'} | "
                     + ' | '.join(str(counts.get(key, 0)) for key in ('通过', '未通过', '执行错误', '未测')) + ' |')
    lines += ['', '## 指标', '', '| 指标 | 本次结果 | 样本数或分子与分母 |', '|---|---:|---:|']
    for name, value in metrics.items():
        result = value['value']
        if 'denominator' in value:
            detail = f"{value['numerator']}/{value['denominator']}"
            rendered = f'{result:.1%}' if result is not None else '不可计算'
        else:
            detail = str(value['cases'])
            rendered = '不可计算' if result is None else f'{result:.1%}' if ('Recall' in name or '命中率' in name) else str(result)
        lines.append(f'| {name} | {rendered} | {detail} |')
    lines += ['', '预算按推荐商品是否存在预算内 SKU 统计。硬条件进一步要求同一 SKU 满足预算和在库条件。空卡片率另列。',
              '对话观测点位于后端 WebSocket 事件发布入口。耗时包含从受理到查询最终状态的等待。',
              'Token 仅汇总模型提供的计量字段。未返回用量的调用不计入已观测汇总。',
              '精确规格用例分别验证 SKU 召回与最终卡片是否给出对应规格。', '',
              '## 用例结果', '', '| 用例 | 模式 | 结果 | 未通过原因或备注 |', '|---|---|---|---|']
    for row in rows:
        reason = '。'.join(row['failures']).replace('|', '｜').replace('\n', ' ')
        lines.append(f"| {row['caseId']} | {'检索' if row['lane'] == 'retrieval' else '对话'} | {row['result']} | {reason} |")
    lines += ['', '## 原始记录', '', '- [运行配置](run.json)', '- [逐条判定](results.json)',
              '- [检索、事件和最终结果](actual.jsonl)', '- [模型输出与用量](model.jsonl)',
              '- 本地执行日志为 `maven.log`，由评测运行器生成。', '']
    if meta.get('smoke') and (output / 'prompt-versions.json').exists():
        # 从本轮保存的快照生成报告，即使之后发布了新模板，仍能核对当时使用的版本和摘要。
        snapshots = json.loads((output / 'prompt-versions.json').read_text(encoding='utf-8'))
        lines += ['## Prompt 版本', '', '| 模板 | 版本 | 内容摘要 |', '|---|---:|---|']
        for key, snapshot in snapshots.items():
            lines.append(f"| {key} | {snapshot['version']} | `{snapshot['hash']}` |")
        lines.append('')
    (output / 'report.md').write_text('\n'.join(lines), encoding='utf-8')
