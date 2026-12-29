"""按消息查询受控日志。可选价格表按每百万 Token 计价，仅报告已观测部分。"""
import argparse
from collections import defaultdict
from decimal import Decimal
import json
from pathlib import Path
import re


def report(paths, message, prices):
    # 同一条消息可能调用不同模型，各自按输入和输出累计。没有观测值的方向保留 None。
    usage = defaultdict(lambda: {'calls': 0, 'input': None, 'output': None, 'missing': 0})
    events = []
    prefix = re.compile(r'\bAI traceId=([\w-]+) messageId=' + str(message) + r' event=([a-z_]+) (.*)$')
    model = re.compile(r'operation=(\w+) model=([\w.:/-]+) inputTokens=(\d+|null) outputTokens=(\d+|null)')
    for path in paths:
        with path.open(encoding='utf-8', errors='replace') as stream:
            for line in stream:
                match = prefix.search(line)
                if not match:
                    continue
                events.append(match[0])
                if match[2] != 'model':
                    continue
                call = model.match(match[3])
                if not call:
                    raise ValueError('模型记录格式不匹配，无法统计')
                operation, name, consumed, generated = call.groups()
                row = usage[name]
                row['calls'] += 1
                for direction, amount in [('input', consumed), ('output', generated)]:
                    if direction == 'output' and operation == 'EMBEDDING':
                        continue
                    # 按缺失字段计数。例如一次对话调用的输入和输出都未知，missing 增加两次。
                    if amount == 'null':
                        row['missing'] += 1
                        continue
                    row[direction] = (row[direction] or 0) + int(amount)
                    rate = prices.get(name, {}).get(direction)
                    if rate is not None:
                        # 价格表以每百万 Token 为单位。只累加有用量且有单价的部分，避免把未知费用算成免费。
                        row['subtotal'] = row.get('subtotal', Decimal(0)) + Decimal(str(rate)) * int(amount) / 1000000
                    elif prices:
                        row['unpriced'] = row.get('unpriced', 0) + 1
    return events, usage


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('message', type=int)
    parser.add_argument('logs', type=Path, nargs='+')
    parser.add_argument('--prices', type=Path, help='同一币种，每百万 Token 的 input/output 单价 JSON')
    args = parser.parse_args()
    prices = json.loads(args.prices.read_text(encoding='utf-8'), parse_float=Decimal) if args.prices else {}
    events, usage = report(args.logs, args.message, prices)
    if not events:
        parser.error('没有匹配记录，请检查消息编号和日志时间范围')
    print(*events, sep='\n')
    print('仅统计所选日志中可观测的用量，missing 为缺失字段数，subtotal 仅为已知单价部分的估算。')
    print(json.dumps(usage, ensure_ascii=False, indent=2, default=str))
