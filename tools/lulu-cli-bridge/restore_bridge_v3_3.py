#!/usr/bin/env python3
'''把 tools/lulu-cli-bridge/bridge.py 恢复为 v3.3 松绑版。

用法（在仓库根目录执行）：
    python3 tools/lulu-cli-bridge/restore_bridge_v3_3.py

从 git 历史取回原始 bridge.py，应用 6 处修改，
通过 py_compile 与 --self-test 后才写回文件。
'''
import subprocess
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
REL = 'tools/lulu-cli-bridge/bridge.py'
TARGET = REPO / REL
BASE = '717f5ff'
Q = chr(34)
NL = chr(10)
ORIGINAL_BLOB = 'd92c058920d97d0ccbe8138125355d48f2da98c7'


def original_text():
    for cmd in (
        ['git', '-C', str(REPO), 'show', BASE + ':' + REL],
        ['git', '-C', str(REPO), 'cat-file', '-p', ORIGINAL_BLOB],
    ):
        r = subprocess.run(cmd, capture_output=True, text=True)
        if r.returncode == 0 and 'TIMEOUT = 150' in r.stdout:
            return r.stdout
    sys.exit('没有找到原始 bridge.py：请在仓库根目录、且 git 历史完整的情况下运行')


def replace_once(text, old, new):
    if text.count(old) != 1:
        sys.exit('预期唯一匹配但没找到：' + old[:60])
    return text.replace(old, new, 1)


def patch(text):
    text = replace_once(text, 'TIMEOUT = 150' + NL + 'QUEUE_TIMEOUT = 45' + NL,
                        'TIMEOUT = 300' + NL + 'QUEUE_TIMEOUT = 90' + NL)
    text = replace_once(text, 'VERSION = ' + Q + '3.2' + Q, 'VERSION = ' + Q + '3.3' + Q)
    text = replace_once(text, 'bridge v3.2, experimental', 'bridge v3.3, experimental')
    text = replace_once(text, 'stage_long_prompts=False, fast_preload=False)',
                        'stage_long_prompts=True, fast_preload=False)')

    lines = text.split(NL)

    drop = [i for i, l in enumerate(lines)
            if l.lstrip().startswith('raise Failure(502,') and 'SUSPECTED_TRUNCATION' in l]
    if len(drop) != 1:
        sys.exit('没找到唯一的丢弃回复语句')
    lines[drop[0]] = '        # v3.3: 到这一步只记录诊断，不再丢弃整条回复（旧版在这里 raise 丢弃）'

    call = [i for i, l in enumerate(lines) if l.strip() == 'check_reply_truncation(reply, timing)']
    if len(call) != 1:
        sys.exit('没找到唯一的自测调用点')
    start = call[0]
    if lines[start - 1].strip() != 'try:':
        sys.exit('自测调用点上文不是 try:')
    end = next((i for i in range(start, start + 12) if lines[i].lstrip().startswith('raise AssertionError(')), None)
    if end is None:
        sys.exit('没找到自测里旧的断言')
    lines[start - 1:end + 1] = [
        '        check_reply_truncation(reply, timing)',
        '        # v3.3: flagged but still delivered to the app.',
        '        assert timing[' + Q + 'truncation' + Q + '] == ' + Q + 'suspected' + Q + ' and timing[' + Q + 'marker_bytes' + Q + '] > 0',
    ]

    arg = [i for i, l in enumerate(lines)
           if l.startswith('    parser.add_argument(' + Q + '--stage-long-prompts' + Q)]
    if len(arg) != 1:
        sys.exit('没找到 --stage-long-prompts 参数')
    i = arg[0]
    if 'help=' not in lines[i + 1]:
        sys.exit('--stage-long-prompts 参数结构不符合预期')
    lines[i:i + 2] = [
        '    parser.add_argument(' + Q + '--stage-long-prompts' + Q + ', dest=' + Q + 'stage_long_prompts' + Q + ', action=' + Q + 'store_true' + Q + ', default=True,',
        '                        help=' + Q + 'Allow one extra model turn to stage long context before answering (default)' + Q + ')',
        '    parser.add_argument(' + Q + '--no-stage-long-prompts' + Q + ', dest=' + Q + 'stage_long_prompts' + Q + ', action=' + Q + 'store_false' + Q + ',',
        '                        help=' + Q + 'Refuse oversized prompts instead of staging them' + Q + ')',
    ]
    return NL.join(lines)


def main():
    patched = patch(original_text())
    tmp = TARGET.with_suffix('.py.v33check')
    tmp.write_text(patched, encoding='utf-8')
    try:
        subprocess.run([sys.executable, '-m', 'py_compile', str(tmp)], check=True)
        subprocess.run([sys.executable, str(tmp), '--self-test'], check=True)
    except subprocess.CalledProcessError:
        tmp.unlink(missing_ok=True)
        sys.exit('自测未通过，未写入文件')
    tmp.unlink(missing_ok=True)
    TARGET.write_text(patched, encoding='utf-8')
    print('OK: ' + REL + ' 已更新为 v3.3（松绑超时/排队、默认分段长文、截断标记不再丢弃回复）')


if __name__ == '__main__':
    main()
