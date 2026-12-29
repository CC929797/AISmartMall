"""步骤 17 入口。Maven 运行真实业务链路，本机模型代理记录本轮实际模型输出。"""

import argparse
import hashlib
import json
import math
import os
import re
import shutil
import subprocess
import threading
import time
import uuid
from collections import Counter
from datetime import datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.error import HTTPError
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener

from score import evaluate, read_jsonl


EVALS = Path(__file__).resolve().parent
ROOT = EVALS.parent
DATASET = EVALS / 'datasets/shopping-v1.jsonl'
FIXTURE = EVALS / 'fixtures/catalog-v1.json'
RELAY_PORT = 18771
# 固定用例、模式和判定口径。变更集合时必须升级版本，不能按结果剔除失败样本。
SMOKE_V1 = ('P01', 'P04', 'P07', 'P11', 'P14', 'P16', 'F01', 'F05', 'C01', 'O01', 'O04', 'O06')


def smoke_passed(output):
    report = json.loads((output / 'results.json').read_text(encoding='utf-8'))
    rows = report['cases']
    # 只看已有样本的通过率会漏掉整条缺失的用例，因此还要核对完整对话的编号集合。
    return (all(row['result'] == '通过' for row in rows)
            and {row['caseId'] for row in rows if row['lane'] == 'dialogue'} == set(SMOKE_V1)
            and (output / 'prompt-versions.json').is_file())



def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def provider_config(path):
    source = path.read_text(encoding='utf-8-sig')
    match = re.search(r'(?m)^    openai:[ \t]*\n((?:^      [^\n]*\n|^\n)*)', source)
    if not match:
        raise ValueError('Missing spring.ai.openai configuration')
    block = match[1]

    def value(key):
        rows = re.findall(r'(?m)^ +'+re.escape(key)+r':[ \t]*([^\n]+)', block)
        return [re.sub(r'\$\{([^}:]+)(?::([^}]*))?\}', lambda m: os.environ.get(m[1], m[2] or ''),
                       row.split(' #', 1)[0].strip().strip('\"\'')) for row in rows]

    models = value('model')
    config = {'base': value('base-url')[0].rstrip('/'), 'key': value('api-key')[0], 'chat': models[0],
              'embedding': models[1], 'chatPath': value('completions-path')[0],
              'embeddingPath': value('embeddings-path')[0]}
    base = urlsplit(config['base'])
    if base.scheme != 'https' or not base.hostname or base.username or base.query or base.fragment or not config['key']:
        raise ValueError('A configured HTTPS provider with credentials is required')
    if any(not re.fullmatch(r'/[A-Za-z0-9_./-]+', config[key]) or config[key].startswith('//')
           for key in ('chatPath', 'embeddingPath')):
        raise ValueError('Provider paths must be relative HTTPS endpoint paths')
    return config


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def lexical_embedding(text):
    clean = ''.join(re.findall(r'[\w]+', text.casefold()))
    terms = Counter([*clean, *(clean[index:index+2] for index in range(len(clean) - 1))])
    vector = [0.0] * 1024
    for term, count in terms.items():
        slot = int.from_bytes(hashlib.sha256(term.encode()).digest()[:4], 'big') % len(vector)
        vector[slot] += math.sqrt(count)
    length = math.sqrt(sum(value * value for value in vector)) or 1
    return [value / length for value in vector]


def synthetic_completion(last, stage, context, cases):
    case = cases.get(context.get('caseId'), {})
    question = context.get('question', '')
    if stage == 'intent':
        intent = 'PRODUCT_SEARCH' if context.get('turn', 0) < len(case.get('turns', [])) - 1 else case.get('intent', 'CHAT')
        # 步骤 21 将政策问答与普通闲聊分开，旧基线数据集保留其原始意图，便于复算。
        if case.get('group') in ('faq', 'faq-unknown'):
            intent = 'FAQ'
        answer = {'intent': intent}
        order = re.search(r'E17[0-9a-f]{7}ORDER[A-Z]+(?:_1)?', question)
        if order:
            target = order[0]
            field = 'orderItemId' if target.endswith('_1') else ('payOrderId' if target.endswith('PAY') else 'orderId')
            answer[field] = target
        return json.dumps(answer)
    if stage == 'selection':
        ids = list(dict.fromkeys(re.findall(r'"productId"\s*:\s*"(E17[0-9a-f]{7}\d+)"', last)))
        return json.dumps([{'productId': item} for item in ids[:4]])
    if case.get('faq'):
        faq = next(row for row in json.loads(FIXTURE.read_text(encoding='utf-8'))['faqs'] if row['key'] == case['faq'])
        # 只选本轮确实收到的片段，用真实来源编号，不能假定目标排在 F1。
        for match in re.finditer(r'\{[^{}]*"sourceId"\s*:\s*"F\d+"[^{}]*\}', last):
            source = json.loads(match.group())
            if source.get('content') == faq['answer']:
                return json.dumps(dict(status='OK', answer=source['content'], citations=[source['sourceId']]), ensure_ascii=False)
    if case.get('group') in ('faq', 'faq-unknown'):
        return '{"status":"UNCERTAIN"}'
    return '根据当前知识库内容，暂时无法确认。'


class Relay:
    def __init__(self, config, args, output, cases):
        self.config = config
        self.args = args
        self.output = output
        self.cases = cases
        self.state = {}
        self.lock = threading.Lock()
        self.calls = 0
        self.chars = 0
        self.output_reserve = 0
        self.provider_stop_code = None
        self.client = build_opener(NoRedirect())

    def provider_error(self, code):
        # 欠费需要人工处理。同一轮剩余请求在本机拒绝，保留失败记录，不再发给供应商。
        if code == 'Arrearage':
            with self.lock:
                self.provider_stop_code = code

    def trace(self, row):
        with self.lock, (self.output / 'model.jsonl').open('a', encoding='utf-8') as file:
            file.write(json.dumps(row, ensure_ascii=False) + '\n')

    def consume(self, body):
        model_input = body.get('messages', body.get('input', []))
        chars = len(json.dumps(model_input, ensure_ascii=False))
        tokens = int(body.get('max_tokens') or 0) if 'messages' in body else 0
        with self.lock:
            if (self.provider_stop_code or self.calls + 1 > self.args.max_calls or self.chars + chars > self.args.max_input_chars
                    or self.output_reserve + tokens > self.args.max_output_reserve):
                return None
            self.calls += 1
            self.chars += chars
            self.output_reserve += tokens
            return self.calls

    def handler(self):
        relay = self

        class Handler(BaseHTTPRequestHandler):
            protocol_version = 'HTTP/1.1'

            def handle(self):
                try:
                    super().handle()
                except ConnectionResetError:
                    pass

            def log_message(self, *_):
                return

            def json(self, status, body):
                content = json.dumps(body, ensure_ascii=False).encode()
                self.send_response(status)
                self.send_header('Content-Type', 'application/json; charset=utf-8')
                self.send_header('Content-Length', str(len(content)))
                self.end_headers()
                self.wfile.write(content)

            def do_GET(self):
                self.json(200, {'ok': True}) if self.path == '/health' else self.json(404, {})

            def read_body(self):
                limit = 1024 * 1024
                if self.headers.get('Transfer-Encoding', '').lower() == 'chunked':
                    body = bytearray()
                    while True:
                        length = int(self.rfile.readline(128).split(b';', 1)[0], 16)
                        if length < 0 or len(body) + length > limit:
                            raise ValueError('Invalid request size')
                        if not length:
                            while self.rfile.readline(8192) not in (b'\r\n', b''):
                                pass
                            return bytes(body)
                        body.extend(self.rfile.read(length))
                        if self.rfile.read(2) != b'\r\n':
                            raise ValueError('Invalid chunk terminator')
                size = int(self.headers.get('content-length', '0'))
                if not 0 < size <= limit:
                    raise ValueError('Invalid request size')
                return self.rfile.read(size)

            def do_POST(self):
                if self.path not in ('/context', '/v1/chat/completions', '/v1/embeddings'):
                    return self.json(404, {})
                try:
                    body = json.loads(self.read_body())
                except (ValueError, OSError):
                    self.close_connection = True
                    return self.json(400, {'error': {'message': 'Invalid local request body'}})
                if self.path == '/context':
                    relay.state = body
                    return self.json(200, {'ok': True})
                context = relay.state.copy()
                kind = 'embedding' if self.path.endswith('/embeddings') else 'chat'
                stage = 'embedding'
                last = ''
                if kind == 'chat':
                    last = str(body['messages'][-1]['content'])
                    stage = ('selection' if 'productId 字符串' in last else 'intent' if 'intent、data、orderId' in last else 'answer')
                row = {**context, 'stage': stage, 'model': body.get('model'), 'usage': None,
                       'inputHash': hashlib.sha256(json.dumps(body.get('messages', body.get('input')),
                                                             ensure_ascii=False).encode()).hexdigest()}
                if not context or body.get('tools') or body.get('functions') or body.get('model') != relay.config[kind]:
                    row['error'] = 'Rejected request outside the evaluation scope'
                    relay.trace(row)
                    return self.json(403, {'error': {'message': row['error']}})
                if kind == 'chat':
                    body['max_tokens'] = min(int(body.get('max_tokens') or 512), relay.args.max_tokens_per_chat)
                call = relay.consume(body)
                row['call'] = call
                if call is None:
                    row['error'] = ('Local stop after ' + relay.provider_stop_code if relay.provider_stop_code
                                    else 'Evaluation request budget exhausted')
                    relay.trace(row)
                    return self.json(429, {'error': {'message': row['error']}})
                started = time.monotonic()
                try:
                    if relay.args.mode == 'real':
                        self.forward(body, kind, row)
                    else:
                        self.mock(body, kind, stage, last, context, row)
                except HTTPError as exc:
                    row['providerStatus'] = exc.code
                    try:
                        error = json.load(exc).get('error', {})
                        code = str(error.get('code', ''))
                        if re.fullmatch(r'[A-Za-z0-9_.-]{1,80}', code):
                            row['providerCode'] = code
                            relay.provider_error(code)
                    except (ValueError, AttributeError):
                        pass
                    self.json(exc.code, {'error': {'message': 'Configured provider rejected the request'}})
                except (OSError, ValueError, RuntimeError) as exc:
                    row['error'] = type(exc).__name__
                    self.close_connection = True
                finally:
                    row['durationMs'] = round((time.monotonic() - started) * 1000)
                    relay.trace(row)

            def forward(self, body, kind, row):
                url = relay.config['base'] + relay.config[kind + 'Path']
                data = json.dumps(body, ensure_ascii=False).encode()
                auth = {'Content-Type': 'application/json', 'Authorization': 'Bearer ' + relay.config['key']}
                with relay.client.open(Request(url, data, auth), timeout=35) as source:
                    row['providerStatus'] = source.status
                    if not body.get('stream'):
                        result = json.load(source)
                        row['usage'] = result.get('usage')
                        if kind == 'chat':
                            row['output'] = result['choices'][0]['message'].get('content')
                        self.json(200, result)
                        return
                    self.begin_stream()
                    parts = []
                    for line in source:
                        self.wfile.write(line)
                        self.wfile.flush()
                        if not line.startswith(b'data:') or line[5:].strip() in (b'', b'[DONE]'):
                            continue
                        frame = json.loads(line[5:])
                        row['usage'] = frame.get('usage') or row['usage']
                        choices = frame.get('choices') or []
                        if choices:
                            parts.append(choices[0].get('delta', {}).get('content') or '')
                    row['output'] = ''.join(parts)

            def begin_stream(self):
                self.send_response(200)
                self.send_header('Content-Type', 'text/event-stream; charset=utf-8')
                self.send_header('Connection', 'close')
                self.end_headers()
                self.close_connection = True

            def mock(self, body, kind, stage, last, context, row):
                row['providerStatus'] = 200
                if kind == 'embedding':
                    inputs = body['input'] if isinstance(body['input'], list) else [body['input']]
                    self.json(200, {'object': 'list', 'model': body['model'], 'data': [
                        {'object': 'embedding', 'index': index, 'embedding': lexical_embedding(text)}
                        for index, text in enumerate(inputs)], 'usage': {'prompt_tokens': 0, 'total_tokens': 0}})
                    return
                content = synthetic_completion(last, stage, context, relay.cases)
                row['output'] = content
                common = {'id': 'step17-mock', 'created': int(time.time()), 'model': body['model']}
                if not body.get('stream'):
                    self.json(200, {**common, 'object': 'chat.completion', 'choices': [
                        {'index': 0, 'message': {'role': 'assistant', 'content': content}, 'finish_reason': 'stop'}]})
                    return
                self.begin_stream()
                for part, finish in (({'role': 'assistant', 'content': content}, None), ({}, 'stop')):
                    frame = {**common, 'object': 'chat.completion.chunk', 'choices': [
                        {'index': 0, 'delta': part, 'finish_reason': finish}]}
                    self.wfile.write(('data: ' + json.dumps(frame, ensure_ascii=False) + '\n\n').encode())
                self.wfile.write(b'data: [DONE]\n\n')
                self.wfile.flush()

        return Handler


def run(args, cases):
    dataset = getattr(args, 'dataset', DATASET)
    if args.mode == 'real' and args.provider_config is None:
        raise ValueError('Real evaluation requires an explicit --provider-config')
    config = provider_config(args.provider_config) if args.mode == 'real' else {'chat': 'step17-mock-chat', 'embedding': 'step17-mock-embedding'}
    local_config = (ROOT / 'config/local/web.yml').resolve()
    if not local_config.is_file():
        raise ValueError('Prepare the repository baseline config/local/web.yml first')
    revision = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=ROOT, text=True).strip()
    diff = subprocess.check_output(['git', 'diff', 'HEAD', '--', 'easymall-web/src/main', 'easymall-common/src/main'], cwd=ROOT)
    run_id = uuid.uuid4().hex[:7]
    stamp = datetime.now().strftime('%Y%m%d-%H%M%S')
    strategy = '-' + args.retrieval_mode if args.retrieval_mode else ''
    output = EVALS / 'runs' / (stamp + '-' + args.mode + strategy + '-' + run_id)
    output.mkdir(parents=True)
    meta = {'runId': run_id, 'startedAt': datetime.now().astimezone().isoformat(timespec='seconds'), 'mode': args.mode,
            'caseIds': args.cases, 'suites': args.suites, 'codeRevision': revision, 'mainSourceDiffSha256': hashlib.sha256(diff).hexdigest(),
            'datasetVersion': dataset.stem, 'datasetSha256': digest(dataset), 'fixtureSha256': digest(FIXTURE),
            'chatModel': config['chat'], 'embeddingModel': config['embedding'], 'vectorIndex': 'easymall-eval17-' + run_id,
            'concurrency': 1, 'database': 'easymall_test', 'vectorDimensions': 1024, 'modelMaxCalls': args.max_calls,
            'modelMaxInputChars': args.max_input_chars, 'modelMaxOutputReserve': args.max_output_reserve,
            'modelMaxTokensPerChat': args.max_tokens_per_chat, 'retries': 0, 'verifyDisplayedSkuFacts': True, 'faqCitations': True}
    if args.smoke:
        meta['smoke'] = 'step24-v1'
    print('Evaluation output:', output, flush=True)
    relay = Relay(config, args, output, cases)
    command = [args.maven, '-B', '-ntp', '-Dfile.encoding=UTF-8', '-pl', 'easymall-web', '-am', '-Dtest=Step17EvaluationTest',
               '-Dsurefire.failIfNoSpecifiedTests=false', '-Deval17.enabled=true', '-Dspring.profiles.active=baseline',
               '-Dspring.config.location=file:' + local_config.as_posix(), '-Deval17.root=' + EVALS.as_posix(),
               '-Deval17.output=' + output.as_posix(), '-Deval17.id=' + run_id,
               '-Deval17.cases=' + ','.join(args.cases), '-Deval17.suites=' + ','.join(args.suites),
               '-Deval17.chat=' + config['chat'], '-Deval17.embedding=' + config['embedding']]
    if getattr(args, 'split', None):
        # 步骤 25 在相同隔离空间采集成对样本，单独评分，避免改变历史报告的分母。
        command.append('-Deval25.split=' + args.split)
        meta.update(args.experiment)
        args.output = output
    if args.offline:
        command.append('-o')
    # 步骤 19 用同一组数据分别执行两种策略。省略参数时保留步骤 17 的原运行口径。
    if args.retrieval_mode:
        meta['retrievalMode'] = args.retrieval_mode
        command.append('-Deval19.retrieval-mode=' + args.retrieval_mode)
    if args.maven_repo:
        command.append('-Dmaven.repo.local=' + str(args.maven_repo.resolve()))
    with ThreadingHTTPServer(('127.0.0.1', RELAY_PORT), relay.handler()) as server:
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        with (output / 'maven.log').open('wb') as log:
            code = subprocess.run([*command, 'test'], cwd=ROOT, stdout=log, stderr=subprocess.STDOUT).returncode
        server.shutdown()
        thread.join()
    meta['mavenExitCode'] = code
    meta['finishedAt'] = datetime.now().astimezone().isoformat(timespec='seconds')
    meta['providerRequests'] = relay.calls
    if relay.provider_stop_code:
        meta['providerStopCode'] = relay.provider_stop_code
    meta['modelInputChars'] = relay.chars
    meta['modelOutputReserved'] = relay.output_reserve
    prompts = output / 'prompt-templates.json'
    meta['promptTemplatesSha256'] = digest(prompts) if prompts.exists() else None
    (output / 'run.json').write_text(json.dumps(meta, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    if getattr(args, 'split', None):
        return code
    evaluate(output, DATASET, FIXTURE)
    print('Evaluation report:', output / 'report.md', flush=True)
    # Maven 成功只说明评测程序跑完。业务断言失败时另返回非零退出码，便于自动化流程拦截。
    if args.smoke and not code and not smoke_passed(output):
        print('Smoke regression failed. See results.json for failures or missing samples.')
        return 2
    return code


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--mode', choices=['mock', 'real'], default='mock')
    parser.add_argument('--retrieval-mode', choices=['vector', 'hybrid'])
    parser.add_argument('--provider-config', type=Path)
    parser.add_argument('--cases', nargs='*')
    parser.add_argument('--suites', nargs='+', choices=['retrieval', 'dialogue'], default=['retrieval', 'dialogue'])
    parser.add_argument('--max-calls', type=int, default=135)
    parser.add_argument('--max-input-chars', type=int, default=500000)
    parser.add_argument('--max-output-reserve', type=int, default=125000)
    parser.add_argument('--max-tokens-per-chat', type=int, default=2048)
    parser.add_argument('--maven', default=shutil.which('mvn'))
    parser.add_argument('--maven-repo', type=Path)
    parser.add_argument('--offline', action='store_true')
    parser.add_argument('--smoke', action='store_true', help='步骤 24 固定回归，未通过或缺样本时返回非零')
    args = parser.parse_args()
    if args.smoke:
        if args.cases is not None or args.suites != ['retrieval', 'dialogue'] or args.retrieval_mode == 'vector':
            parser.error('--smoke 固定用例、双套件和 hybrid 模式')
        args.cases = list(SMOKE_V1)
        args.retrieval_mode = 'hybrid'
    cases = {item['id']: item for item in read_jsonl(DATASET)}
    args.cases = args.cases or list(cases)
    if set(args.cases) - cases.keys():
        parser.error('Unknown case IDs: ' + ', '.join(sorted(set(args.cases) - cases.keys())))
    if len(args.cases) != len(set(args.cases)) or len(args.suites) != len(set(args.suites)):
        parser.error('Case IDs and suites must be unique')
    if not args.maven or min(args.max_calls, args.max_input_chars, args.max_output_reserve, args.max_tokens_per_chat) < 1:
        parser.error('Maven and positive run budgets are required')
    raise SystemExit(run(args, cases))


if __name__ == '__main__':
    main()
