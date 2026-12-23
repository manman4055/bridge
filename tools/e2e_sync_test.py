import socket, struct, threading, time, zlib

MAGIC = b'\x00\xff\xff\x00\xfe\xfe\xfe\xfe\xfd\xfd\xfd\xfd\x12\x34\x56\x78'
BNUK = ('127.0.0.1', 19132)
BJAVA = ('127.0.0.1', 25565)

def vi(n):
    o = bytearray()
    while True:
        b = n & 0x7F; n >>= 7
        if n: o.append(b | 0x80)
        else: o.append(b); break
    return bytes(o)

def rvi(buf, p):
    v = 0; s = 0
    while True:
        b = buf[p]; p += 1; v |= (b & 0x7F) << s; s += 7
        if not (b & 0x80): return v, p

def jstr(s):
    b = s.encode('utf-8'); return vi(len(b)) + b

def rjstr(buf, p):
    n, p = rvi(buf, p); return buf[p:p+n].decode('utf-8', 'replace'), p+n

def jpkt(pid, body=b''):
    b = vi(pid) + body; return vi(len(b)) + b

def lp(s):
    b = s.encode('utf-8'); return struct.pack('>H', len(b)) + b

def rlp(buf, p):
    n = struct.unpack('>H', buf[p:p+2])[0]; return buf[p+2:p+2+n].decode('utf-8','replace'), p+2+n

def addr(ip='127.0.0.1', port=19132):
    return b'\x04' + bytes(255 - int(x) for x in ip.split('.')) + struct.pack('>H', port)

def encap(payload, seq, msg, rel=2, split=None):
    """Nukkit 0.14.3 格式: bitlen 只计 payload; messageIndex 按可靠数据报"""
    flags = rel << 5 | (0x10 if split else 0)
    rest = b''
    if rel >= 2 and rel != 5: rest += msg.to_bytes(3, 'little')
    if rel in (1, 3, 4): rest += b'\x00\x00\x00\x00'
    if split:
        cnt, sid, idx = split
        rest += struct.pack('>iHi', cnt, sid, idx)
    bitlen = 8 * len(payload)
    body = bytes([flags]) + struct.pack('>H', bitlen) + rest + payload
    return bytes([0x80 | 4]) + seq.to_bytes(3, 'little') + body

def decap_all(d):
    """解析一个数据报里的全部封装包"""
    out = []
    p = d[4:]
    while len(p) >= 3:
        flags = p[0]
        plen = (struct.unpack('>H', p[1:3])[0] + 7) // 8
        q = p[3:]
        rel = (flags >> 5) & 7
        if rel >= 2 and rel != 5: q = q[3:]
        if rel in (1, 3, 4): q = q[4:]
        if flags & 0x10:
            if len(q) < 10: break
            cnt, sid, idx = struct.unpack('>iHi', q[:10])
            out.append(('SPLIT', cnt, sid, idx, q[10:10+plen]))
        else:
            out.append(('OK', q[:plen]))
        p = q[plen:]
    return out

def batch_decode(inner):
    """BatchPacket: [0x92][len][zlib], 内容=[len][pkt]..."""
    ln = struct.unpack('>I', inner[1:5])[0]
    data = zlib.decompress(inner[5:5+ln])
    out = []; p = 0
    while p + 4 <= len(data):
        l = struct.unpack('>I', data[p:p+4])[0]; p += 4
        if l > len(data) - p: break
        sub = data[p:p+l]; p += l
        if sub and sub[0] == 0x8e: sub = sub[1:]
        out.append(sub)
    return out

class JavaClient:
    def __init__(self):
        self.s = socket.create_connection(BJAVA, 5)
        self.s.settimeout(0.4)
        self.buf = b''; self.compression = -1
        self.events = []; self.running = True
        self.thread = threading.Thread(target=self.loop, daemon=True)

    def send_pkt(self, pid, body=b''):
        payload = vi(pid) + body
        if self.compression >= 0: payload = vi(0) + payload
        self.s.sendall(vi(len(payload)) + payload)

    def read_exact(self, n):
        while len(self.buf) < n:
            d = self.s.recv(65535)
            if not d: raise EOFError('java closed')
            self.buf += d
        r = self.buf[:n]; self.buf = self.buf[n:]; return r

    def read_pkt(self):
        ln = 0; shift = 0
        while True:
            b = self.read_exact(1)[0]
            ln |= (b & 0x7F) << shift; shift += 7
            if not (b & 0x80): break
        data = self.read_exact(ln)
        if self.compression >= 0:
            ulen, p0 = rvi(data, 0)
            data = zlib.decompress(data[p0:]) if ulen > 0 else data[p0:]
        pid, p = rvi(data, 0)
        return pid, data[p:]

    def login(self):
        hs = vi(498) + jstr('127.0.0.1') + struct.pack('>H', 25565) + vi(2)
        self.send_pkt(0x00, hs)
        self.send_pkt(0x00, jstr('JavaTester'))
        while True:
            pid, body = self.read_pkt()
            if pid == 0x03: self.compression, _ = rvi(body, 0)
            elif pid == 0x02:
                uid, p = rjstr(body, 0); name, p = rjstr(body, p)
                print('[JavaClient] LoginSuccess: %s / %s' % (name, uid))
                break
            elif pid == 0x00:
                reason, _ = rjstr(body, 0)
                raise RuntimeError('Login disconnect: ' + reason)
        self.thread.start()

    def chat(self, msg): self.send_pkt(0x03, jstr(msg))

    def loop(self):
        while self.running:
            try: pid, body = self.read_pkt()
            except socket.timeout: continue
            except Exception as e:
                print('[JavaClient] end:', e); break
            try:
                if pid == 0x0E:
                    msg, _ = rjstr(body, 0)
                    self.events.append(('CHAT', msg))
                    print('[JavaClient] CHAT:', msg)
                elif pid == 0x33: pass
                elif pid == 0x05:
                    eid, p = rvi(body, 0); uid = body[p:p+16]; p += 16
                    x, y, z = struct.unpack('>ddd', body[p:p+24])
                    self.events.append(('SPAWN_PLAYER', (x, y, z)))
                    print('[JavaClient] SPAWN_PLAYER eid=%d pos=(%.1f,%.1f,%.1f)' % (eid, x, y, z))
                elif pid == 0x20: self.send_pkt(0x0F, body[:8])
                elif pid == 0x00:
                    eid, p = rvi(body, 0); etype, p = rvi(body, p)
                    self.events.append(('SPAWN_ENTITY', (eid, etype)))
                    print('[JavaClient] SPAWN_ENTITY eid=%d type=%d' % (eid, etype))
            except Exception as e:
                print('[JavaClient] parse error pid=0x%02x: %s' % (pid, e))

class BedrockClient:
    def __init__(self):
        self.s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.s.settimeout(0.4)
        self.ts = int(time.time() * 1000); self.guid = 987654321
        self.events = []; self.running = True
        self.seq = -1; self.rel_msg = 0; self.split_id = 0
        self.thread = threading.Thread(target=self.loop, daemon=True)
        self.splits = {}

    def send_dp(self, payload, rel=2):
        maxp = 1360
        if len(payload) <= maxp:
            self.seq += 1
            mid = self.rel_msg if rel >= 2 else 0
            if rel >= 2: self.rel_msg += 1
            self.s.sendto(encap(payload, self.seq, mid, rel), BNUK)
            return
        chunks = [payload[i:i+maxp] for i in range(0, len(payload), maxp)]
        self.split_id = (self.split_id + 1) & 0xFFFF
        for idx, part in enumerate(chunks):
            self.seq += 1
            mid = self.rel_msg if rel >= 2 else 0
            if rel >= 2: self.rel_msg += 1
            self.s.sendto(encap(part, self.seq, mid, rel, (len(chunks), self.split_id, idx)), BNUK)

    def game(self, pid, body=b''):
        # Nukkit 0.14.3 客户端包格式: [0x8e][pid][数据]
        self.send_dp(b'\x8e' + bytes([pid & 0xFF]) + body, 2)

    def handle_frame(self, frame):
        if not frame: return
        if frame[0] == 0x8e:
            inner = frame[1:]
            if inner and inner[0] == 0x92:
                try: subs = batch_decode(inner)
                except Exception: return
                for sub in subs: self.handle_frame(sub)
                return
            self.handle_frame(inner)
            return
        pid = frame[0] if frame[0] < 128 else frame[0] - 256
        if pid == -112:
            self.events.append(('PLAY_STATUS', struct.unpack('>i', frame[1:5])[0]))
            print('[BedrockClient] PLAY_STATUS=%d' % self.events[-1][1])
        elif pid == -109:
            src, p = rlp(frame, 1); msg, p = rlp(frame, p)
            self.events.append(('CHAT', msg))
            print('[BedrockClient] TEXT:', msg)
        elif pid == -106:
            name, p = rlp(frame, 17)   # frame[0]=pid, uuid=frame[1:17]
            self.events.append(('PLAYER_ADD', name))
            print('[BedrockClient] ADD_PLAYER:', name)
        elif pid == -105:
            eid = struct.unpack('>q', frame[1:9])[0]
            self.events.append(('PLAYER_REMOVE', eid))
        elif pid == -107:
            self.events.append(('START_GAME', len(frame)))
            print('[BedrockClient] START_GAME')
        elif pid == -104:
            eid = struct.unpack('>q', frame[1:9])[0]
            etype = struct.unpack('>i', frame[9:13])[0]
            self.events.append(('ADD_ENTITY', (eid, etype)))

    def login(self):
        s = self.s
        s.sendto(b'\x01' + struct.pack('<Q', self.ts) + MAGIC, BNUK); s.recvfrom(65535)
        s.sendto(b'\x05' + MAGIC + b'\x06' + b'\x00' * (1400 - 18), BNUK); s.recvfrom(65535)
        s.sendto(b'\x07' + MAGIC + addr('127.0.0.1', 19132) + struct.pack('>H', 1400) + struct.pack('>Q', self.guid), BNUK)
        s.recvfrom(65535)
        self.send_dp(b'\x09' + struct.pack('>QQ', self.guid, self.ts) + b'\x00', 0)
        for _ in range(3):
            try: s.recvfrom(65535)
            except socket.timeout: break
        ch = (b'\x13' + addr('127.0.0.1', 19132) + addr('127.0.0.1', s.getsockname()[1])
              + addr() * 10 + struct.pack('>QQ', self.ts, self.ts))
        self.send_dp(ch, 0)
        skin = lp('Standard_Custom') + struct.pack('>H', 8192) + b'\x00' * 8192
        login_body = (lp('BedrockTester') + struct.pack('>ii', 70, 70)
                      + struct.pack('>Q', 111222333)
                      + bytes.fromhex('112233445566778899aabbccddeeff00')
                      + lp('127.0.0.1') + lp('') + skin)
        self.game(0x8f, login_body)
        print('[BedrockClient] LoginPacket 已发送')
        self.thread.start()

    def chat(self, msg):
        # TextPacket: type=CHAT(1) + source + message
        self.game(0x93, b'\x01' + lp('BedrockTester') + lp(msg))

    def loop(self):
        while self.running:
            try: d, _ = self.s.recvfrom(65535)
            except socket.timeout: continue
            except Exception as e:
                print('[BedrockClient] end:', e); break
            if not (0x80 <= d[0] <= 0x8F): continue
            for r in decap_all(d):
                if not r: continue
                if r[0] == 'SPLIT':
                    _, cnt, sid, idx, part = r
                    self.splits.setdefault(sid, {})[idx] = part
                    if len(self.splits[sid]) == cnt:
                        frame = b''.join(self.splits[sid][i] for i in range(cnt))
                        del self.splits[sid]
                        self.handle_frame(frame)
                else:
                    self.handle_frame(r[1])

def main():
    print('=== 双真实客户端 → 双真实服务端 ===')
    b = BedrockClient(); b.login()
    j = JavaClient(); j.login()
    time.sleep(2.0)
    print('\n=== 双向聊天 ===')
    j.chat('Hello from Java 1.14.4')
    time.sleep(1.0)
    b.chat('Hello from Bedrock 0.14.3')
    time.sleep(1.5)
    print('\n=== 结果 ===')
    print('Java 侧:', j.events)
    print('Bedrock 侧:', b.events)
    j_ok = any(e[0] == 'PLAYER_ADD' and e[1] == 'BedrockTester' for e in j.events) or any(e[0] == 'SPAWN_PLAYER' for e in j.events)
    j_chat = any(e[0] == 'CHAT' and 'Bedrock' in e[1] for e in j.events)
    b_ok = any(e[0] == 'PLAYER_ADD' and e[1] == 'JavaTester' for e in b.events)
    b_chat = any(e[0] == 'CHAT' and 'Java' in e[1] for e in b.events)
    print('[Java 看到 Bedrock 玩家]', 'PASS' if j_ok else 'FAIL')
    print('[Java 收到 Bedrock 聊天]', 'PASS' if j_chat else 'FAIL')
    print('[Bedrock 看到 Java 玩家]', 'PASS' if b_ok else 'FAIL')
    print('[Bedrock 收到 Java 聊天]', 'PASS' if b_chat else 'FAIL')
    j.running = False; b.running = False

if __name__ == '__main__': main()
