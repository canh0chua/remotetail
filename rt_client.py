#!/usr/bin/env python3
"""RemoteTail protocol client (stdlib only). Framing: 'RT01' + flags BE int32 + len BE int32 + payload.

Usage: python3 rt_client.py [host] [port] [token]
Host/port/token may also come from RT_HOST / RT_PORT / RT_TOKEN env vars.
No host or token is hardcoded: if either is missing the client errors out.
"""
import os, socket, struct, json, sys, time

MAGIC=b'RT01'; FLAG_JSON=1; FLAG_BINARY=2; FLAG_FIN=4
HOST=sys.argv[1] if len(sys.argv)>1 else os.environ.get('RT_HOST','')
PORT=int(sys.argv[2]) if len(sys.argv)>2 else int(os.environ.get('RT_PORT','5555'))
TOKEN=sys.argv[3] if len(sys.argv)>3 else os.environ.get('RT_TOKEN','')
if not HOST or not TOKEN:
    sys.exit("ERROR: host/token required — pass argv (host [port] [token]) or set RT_HOST/RT_TOKEN env vars")

def send_frame(s, flags, payload=b''):
    if isinstance(payload,str): payload=payload.encode()
    hdr=MAGIC+struct.pack('>II',flags,len(payload))
    print(f">>> frame flags={flags} len={len(payload)} hdr={hdr.hex()} payload={payload[:200]!r}")
    s.sendall(hdr+payload)

def read_exact(s,n):
    buf=b''
    while len(buf)<n:
        chunk=s.recv(n-len(buf))
        if not chunk: raise EOFError(f"EOF after {len(buf)}/{n} bytes: {buf!r}")
        buf+=chunk
    return buf

def read_frame(s, timeout=5):
    s.settimeout(timeout)
    hdr=read_exact(s,12)
    magic,flags,length=hdr[:4],*struct.unpack('>II',hdr[4:12])
    print(f"<<< frame magic={magic!r} flags={flags} len={length} hdr={hdr.hex()}")
    assert magic==MAGIC, magic
    payload=read_exact(s,length) if length else b''
    print(f"<<< payload flags={flags} text={payload.decode('utf-8','replace')!r} hexprefix={payload[:60].hex()}")
    return flags,payload

def main():
    s=socket.create_connection((HOST,PORT),timeout=5)
    print(f"connected {HOST}:{PORT}")
    # auth: server authenticate() expects one frame with {"token": ...} (Json.miniField token)
    send_frame(s,FLAG_JSON,json.dumps({"token":TOKEN}))
    f,p=read_frame(s); print("AUTH REPLY:",p.decode())
    # hello
    send_frame(s,FLAG_JSON,json.dumps({"type":"hello"}))
    f,p=read_frame(s); print("HELLO REPLY:",p.decode())
    # shell (expect Shizuku unavailable binary + done exit -2)
    send_frame(s,FLAG_JSON,json.dumps({"type":"shell","command":"id; echo hello-from-client"}))
    try:
        for i in range(5):
            f,p=read_frame(s,timeout=4)
            if f & FLAG_FIN: break
            if (f & FLAG_JSON) and b'"done"' in p: break
    except Exception as e:
        print("SHELL read ended:",repr(e))
    # push: server handlePush reads NEXT frame as binary payload, writes to path, replies stored, then handleShell(pm install...) -> Shizuku unavailable
    dummy=b'DUMMY-APK-CONTENT-1234\n'
    send_frame(s,FLAG_JSON,json.dumps({"type":"push","path":"/data/user/0/com.remotetail.debug/cache/rt-test.apk"}))
    send_frame(s,FLAG_BINARY,dummy)
    try:
        for i in range(6):
            f,p=read_frame(s,timeout=4)
            if f & FLAG_FIN: break
            if (f & FLAG_JSON) and (b'"done"' in p or b'"stored"' in p and i>0): 
                # stored is followed by shell output frames; continue until done
                if b'"done"' in p: break
    except Exception as e:
        print("PUSH read ended:",repr(e))
    # stray binary (server handleUpload -> unexpected upload frame)
    send_frame(s,FLAG_BINARY,b'stray')
    try:
        f,p=read_frame(s,timeout=4); print("STRAY REPLY:",p.decode())
    except Exception as e:
        print("STRAY read ended:",repr(e))
    # wrong type
    send_frame(s,FLAG_JSON,json.dumps({"type":"bogus"}))
    try:
        f,p=read_frame(s,timeout=4); print("BOGUS REPLY:",p.decode())
    except Exception as e:
        print("BOGUS read ended:",repr(e))
    send_frame(s,FLAG_FIN,b'')
    s.close(); print("done, closed")

if __name__=='__main__': main()
