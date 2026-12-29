"""步骤 25。采集隔离对照数据，旧版 run.py 调用方式保持不变。"""
import argparse
import json
import os
import platform
import shutil
import subprocess
import time
import xml.etree.ElementTree as ET
from pathlib import Path

from run import ROOT, EVALS, FIXTURE, digest, read_jsonl, run

LOCK = EVALS / 'datasets/phase25-v2.json'
SUITES = ('AiActionMySqlIT', 'RefundMySqlIT')


def frozen(split):
    spec = json.loads(LOCK.read_text(encoding='utf8'))
    data = {}
    for key, file in spec['files'].items():
        path = EVALS / file['path']
        if digest(path) != file['sha256']:
            raise ValueError(f'{path.name} 已变化，请另建版本并说明改动原因')
        if key == 'fixture':
            if path != FIXTURE:
                raise ValueError('商品快照与运行器不一致')
            continue
        rows = read_jsonl(path)
        data[key] = {r['id']: r for r in rows}
        if not rows or len(data[key]) != len(rows):
            raise ValueError('空数据或重复样本编号')
    tune = {tuple(r['turns']) for r in data['tune'].values()}
    if data['test'].keys() & data['tune'].keys() or any(tuple(r['turns']) in tune for r in data['test'].values()):
        raise ValueError('调参集与验收集存在完全重复的样本')
    return EVALS / spec['files'][split]['path'], data[split]


def workflows(args):
    # 在固定的 easymall_test 库用模拟执行器与支付渠道断言确认、金额、状态和幂等。
    env_file = ROOT.parent / 'runtime/phase0/baseline.env'
    cmd = [args.maven, '-B', '-ntp', '-pl', 'easymall-common', '-am',
           '-Dtask.mysql.integration=true', '-Dorder.mysql.integration=true',
           '-Drefund.mysql.integration=true', '-Dtask.mysql.env-file=' + env_file.as_posix(),
           '-Dtest=' + ','.join(SUITES), '-Dsurefire.failIfNoSpecifiedTests=false']
    if args.maven_repo:
        cmd.append('-Dmaven.repo.local=' + str(args.maven_repo.resolve()))
    if args.offline:
        cmd.append('-o')
    start = time.time()
    with (args.output / 'workflows.log').open('wb') as log:
        code = subprocess.run([*cmd, 'test'], cwd=ROOT, stdout=log, stderr=subprocess.STDOUT).returncode
    results = []
    for suite in SUITES:
        path = ROOT / 'easymall-common/target/surefire-reports' / f'TEST-com.easymall.task.{suite}.xml'
        if not path.exists() or path.stat().st_mtime < start:
            continue
        for case in ET.parse(path).iter('testcase'):
            outcome = next((tag for tag in ('failure', 'error', 'skipped') if case.find(tag) is not None), 'ok')
            results.append(dict(suite=suite, caseId=case.get('name'), status=outcome,
                                durationMs=round(float(case.get('time')) * 1000)))
    (args.output / 'workflows.jsonl').write_text(''.join(json.dumps(x, ensure_ascii=False)+'\n' for x in results), encoding='utf8')
    return code


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--split', choices=['tune', 'test'], required=True)
    parser.add_argument('--mode', choices=['mock', 'real'], default='mock')
    parser.add_argument('--provider-config', type=Path)
    parser.add_argument('--maven', default=shutil.which('mvn'))
    parser.add_argument('--maven-repo', type=Path)
    parser.add_argument('--offline', action='store_true')
    parser.add_argument('--repeat', type=int, default=1)
    parser.add_argument('--max-calls', type=int)
    parser.add_argument('--max-input-chars', type=int)
    parser.add_argument('--max-output-reserve', type=int)
    parser.add_argument('--capture-only', action='store_true', help='只采集原始记录，后续使用 score25.py 评分')
    opts = parser.parse_args()
    if opts.mode == 'real' and not all([opts.provider_config, opts.max_calls, opts.max_input_chars, opts.max_output_reserve]):
        parser.error('真实模型需显式指定供应商配置与每轮三项预算')
    limits = (opts.max_calls, opts.max_input_chars, opts.max_output_reserve)
    if not opts.maven or not 1 <= opts.repeat <= 10 or any(n is not None and n < 1 for n in limits):
        parser.error('请检查 Maven、正数预算及重复次数（1 至 10）')
    opts.max_calls, opts.max_input_chars, opts.max_output_reserve = (x or y for x,y in zip(limits,(600,2400000,700000)))
    opts.smoke, opts.retrieval_mode, opts.max_tokens_per_chat = False, 'hybrid', 2048
    opts.suites = ['retrieval','dialogue','text']
    opts.dataset, cases = frozen(opts.split)
    opts.cases = list(cases)
    files = [EVALS / f for f in ['run.py','phase25.py','score.py','score25.py']]
    files.append(ROOT / 'easymall-web/src/test/java/com/easymall/task/Step17EvaluationTest.java')
    opts.experiment = dict(split=opts.split, protocol='phase25-v2', lockSha256=digest(LOCK),
                           fixtureVersion='catalog-v1', hardware=dict(os=platform.platform(), cpu=platform.processor(),
                           logicalCores=os.cpu_count()), source={f.name:digest(f) for f in files if f.exists()})
    outputs = []
    exit_code = 0
    for index in range(opts.repeat):
        opts.experiment.update(repetition=index+1, repetitions=opts.repeat)
        code = run(opts,cases)
        if code:
            return code
        outputs.append(opts.output)
        code = workflows(opts)
        if code:
            return code
        if not opts.capture_only:
            from score25 import score
            if not score(opts.output):
                exit_code = 2
        # 本轮保留原始结果和失败断言，后续重复轮次不再创建新的供应商连接。
        meta = json.loads((opts.output / 'run.json').read_text(encoding='utf8'))
        if meta.get('providerStopCode'):
            print('供应商已停止服务，取消后续轮次', meta['providerStopCode'])
            exit_code = 2
            break
    if len(outputs) > 1 and not opts.capture_only:
        from score25 import compare
        compare(outputs)
    return exit_code


if __name__ == '__main__':
    raise SystemExit(main())
