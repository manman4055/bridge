"""
从官方 1.14.4 服务端 jar 中提取 "包名 -> 包 ID" 映射，以及每个包的字段序列化顺序。

原理
----
1) 包 ID：net.minecraft.network.ConnectionProtocol 的静态初始化块（jd$1..jd$4）按顺序调用
   addPacket(PacketFlow, Class)，注册顺序即为该方向上的包 ID（从 0 开始）。
2) 字段顺序：解析每个包的 write(FriendlyByteBuf) 方法字节码，取出其中对 FriendlyByteBuf
   的调用序列，即为线上传输的字段顺序（VarInt / Boolean / String / Position ...）。
3) 混淆还原：配合 Mojang 官方映射表 client.txt，把混淆类名/方法名还原成可读名称。

用法
----
  python3 extract_java_packets.py <server-1.14.4.jar> <client.txt> <输出 json>
"""

import json
import os
import re
import subprocess
import sys
import tempfile

CLASS_RE = re.compile(r'^([\w.$]+) -> ([\w$]+):$')
# 方法行可能带 "52:54:" 行号前缀
METHOD_RE = re.compile(
    r'^\s*(?:\d+:\d+:)?\s*(?:[\w.$<>,\[\]?\s]+?)\s+([\w$]+)\(([^)]*)\)\s*->\s*([\w$]+)\s*$')
FIELD_RE = re.compile(
    r'^\s*(?:\d+:\d+:)?\s*([\w.$<>,\[\]?\s]+?)\s+([\w$]+)\s*->\s*([\w$]+)\s*$')


def parse_mappings(path):
    """返回 (obf->official 类名, 官方类->{'fields':[..], 'methods': {sig: [official_sig]}})"""
    obf2off = {}
    classes = {}
    cur = None
    for raw in open(path, encoding='utf-8', errors='replace'):
        line = raw.rstrip('\n')
        if not line.strip() or line.lstrip().startswith('#'):
            continue
        m = CLASS_RE.match(line.strip())
        if m:
            official, obf = m.group(1), m.group(2)
            obf2off[obf] = official
            cur = classes.setdefault(official, {'fields': [], 'methods': {}})
            continue
        if cur is None:
            continue
        m = METHOD_RE.match(line)
        if m:
            name, args, obf = m.group(1), m.group(2).strip(), m.group(3)
            key = '%s:(%s)' % (obf, normalize_args(args))
            cur['methods'].setdefault(key, []).append(
                '%s(%s)' % (name, normalize_args(args)))
            continue
        m = FIELD_RE.match(line)
        if m:
            ftype, fname, obf = m.group(1).strip(), m.group(2), m.group(3)
            cur['fields'].append({'type': ftype, 'name': fname, 'obf': obf})
    return obf2off, classes


CONNECTION_PROTOCOL = {
    'HANDSHAKING': 'jd$1',
    'PLAY': 'jd$2',
    'STATUS': 'jd$3',
    'LOGIN': 'jd$4',
}


def javap(classdir, *names):
    out = subprocess.run(
        ['javap', '-c', '-p', '-classpath', classdir] + list(names),
        capture_output=True, text=True)
    return out.stdout


def parse_packet_ids(classdir):
    """返回 {obfClass: {'state':..,'flow':..,'id':..}}（id = 该方向上的注册序号）"""
    text = javap(classdir, *CONNECTION_PROTOCOL.values())
    result = {}
    flow = None
    counters = {}
    for blk in re.split(r'(?m)^(?:final )?class ', text):
        for state, obfcls in CONNECTION_PROTOCOL.items():
            if not blk.startswith(obfcls):
                continue
            for ln in blk.splitlines():
                if 'getstatic' in ln and 'Field kd.b' in ln:
                    flow = 'CLIENTBOUND'
                elif 'getstatic' in ln and 'Field kd.a' in ln:
                    flow = 'SERVERBOUND'
                elif 'ldc' in ln and '// class ' in ln and flow:
                    cls = ln.split('// class ')[1].strip()
                    key = (state, flow)
                    idx = counters.get(key, 0)
                    counters[key] = idx + 1
                    result[cls] = {'state': state, 'flow': flow, 'id': idx}
    return result


CALL_RE = re.compile(
    r'invokevirtual\s+#\d+\s+//\s+Method\s+je\.([\w$]+):(\([^)]*\))')
WRITE_DECL_RE = re.compile(r"\bvoid\s+[\w$]+\(je\)")


def parse_write_sequences(classdir, obf_classes, friendly_methods):
    """返回 {obfClass: [字段读写方法名,...]}"""
    if not obf_classes:
        return {}
    text = javap(classdir, *obf_classes)
    out = {}
    for m in re.finditer(
            r'(?m)^(?:public |final |abstract |static )*class ([\w$]+)[^\n]*\{', text):
        obf = m.group(1)
        start = m.end()
        nxt = re.search(r'(?m)^(?:public |final |abstract |static )*'
                        r'(?:class|interface) [\w$]+', text[start:])
        block = text[start:start + nxt.start()] if nxt else text[start:]
        seq = parse_one_write(block, friendly_methods)
        if seq:
            out[obf] = seq
    return out


def parse_one_write(block, friendly_methods):
    """在 class 块里找到 write(FriendlyByteBuf) 方法并解析其对 FriendlyByteBuf 的调用序列。

    包类里同时存在 read(je) 与 write(je) 两个方法，二者对 FriendlyByteBuf 的调用前缀不同，
    取"write 调用最多"的那个即为写方法。"""
    lines = block.splitlines()
    decls = [i for i, ln in enumerate(lines) if WRITE_DECL_RE.search(ln)]
    best = None
    best_score = -1
    for idx in decls:
        seq = extract_calls(lines, idx, friendly_methods)
        if not seq:
            continue
        score = sum(1 for c in seq if c.startswith('write'))
        if score > best_score:
            best_score = score
            best = seq
    return best


def extract_calls(lines, idx, friendly_methods):
    seq = []
    in_code = False
    for ln in lines[idx:]:
        if 'Code:' in ln:
            in_code = True
            continue
        if in_code:
            if re.match(r'^\s+\d+:\s+\w', ln):
                c = CALL_RE.search(ln)
                if c:
                    name = c.group(1)
                    desc = c.group(2)
                    off = friendly_methods.get(name + desc)
                    if off is None:
                        off = friendly_methods.get(name)
                    seq.append(off if off else name)
                continue
            if ln.strip() == '':
                break
    return seq


def normalize_args(a):
    a = a.strip()
    if not a:
        return ''
    out = []
    for p in [x.strip() for x in a.split(',') if x.strip()]:
        if p.startswith('int'):
            out.append('I')
        elif p.startswith('long'):
            out.append('J')
        elif p.startswith('double'):
            out.append('D')
        elif p.startswith('float'):
            out.append('F')
        elif p.startswith('boolean'):
            out.append('Z')
        elif p.startswith('byte'):
            out.append('B')
        elif p.startswith('short'):
            out.append('S')
        elif p.startswith('char'):
            out.append('C')
        elif p.startswith('void'):
            out.append('V')
        else:
            out.append('L' + p.replace('.', '/') + ';')
    return ''.join(out)


def build_friendly_methods(classes):
    """返回 FriendlyByteBuf 方法名映射（同时收录可读名与混淆名两种写法）：
       {'readInt(I)': 'readInt(I)', 'a(I)': 'writeVarInt(I)', ...}"""
    fb = classes.get('net.minecraft.network.FriendlyByteBuf')
    if not fb:
        return {}
    out = {}
    for sig, officials in fb['methods'].items():
        obf = sig[:sig.index(':')]
        off = officials[0]
        name = off.partition('(')[0]
        desc = sig[sig.index('('):]
        out[name + desc] = off
        out[obf + desc] = off
        out.setdefault(name, off)
        out.setdefault(obf, off)
    return out


def main():
    if len(sys.argv) < 4:
        print(__doc__)
        return 1
    jar, mapping, outpath = sys.argv[1], sys.argv[2], sys.argv[3]

    obf2off, classes = parse_mappings(mapping)
    friendly = build_friendly_methods(classes)

    with tempfile.TemporaryDirectory() as td:
        subprocess.run(['unzip', '-oq', jar, '*.class', '-d', td], check=True)
        raw_ids = parse_packet_ids(td)
        if not raw_ids:
            print('错误：未能从 jar 中解析出包注册表', file=sys.stderr)
            return 2
        writes = parse_write_sequences(td, list(raw_ids.keys()), friendly)

    packets = {}
    for obf, meta in raw_ids.items():
        official = obf2off.get(obf, '?')
        packets[official] = {
            'id': meta['id'],
            'state': meta['state'],
            'flow': meta['flow'],
            'obf': obf,
            'write': writes.get(obf, []),
            'fields': [
                {'type': f['type'], 'name': f['name']}
                for f in classes.get(official, {}).get('fields', [])
            ],
        }

    doc = {
        'protocol': 393,
        'mcVersion': '1.14.4',
        'note': '包 ID 来自官方 1.14.4 服务端 jar 的 ConnectionProtocol 注册顺序（权威）',
        'packets': packets,
    }
    os.makedirs(os.path.dirname(os.path.abspath(outpath)), exist_ok=True)
    with open(outpath, 'w', encoding='utf-8') as f:
        json.dump(doc, f, ensure_ascii=False, indent=1)

    print('提取完成：%d 个包 -> %s' % (len(packets), outpath))
    for key in ('ClientboundLoginPacket', 'ClientboundLevelChunkPacket',
                'ClientboundAddPlayerPacket', 'ClientboundMoveEntityPacket',
                'ClientboundPlayerPositionPacket', 'ClientboundKeepAlivePacket',
                'ClientboundPlayerInfoPacket', 'ClientboundAddEntityPacket'):
        for name, v in packets.items():
            if name.endswith('.' + key):
                print('  %-32s id=0x%02X %-12s write=%s' % (
                    name.split('.')[-1], v['id'], v['flow'],
                    ','.join(v['write'][:8])))
    return 0


if __name__ == '__main__':
    sys.exit(main())
