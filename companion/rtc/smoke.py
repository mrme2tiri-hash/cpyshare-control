"""Run with python3 smoke.py <host-binary> on Linux."""
import os, socket, struct, subprocess, sys, signal

signal.alarm(15)
ip = os.environ.get('RTC_TEST_IP', '127.0.0.1')
ident = os.urandom(4).hex()
with socket.socket(socket.AF_UNIX) as capture:
    capture.bind('\0scrcpy_' + ident)
    capture.listen()
    def peer(*args):
        return subprocess.Popen([sys.argv[1], ip, *args], stdin=subprocess.PIPE, stdout=subprocess.PIPE)
    source, viewer = peer(ident), peer()
    try:
        for a,b in [(viewer,source),(source,viewer)]:
            line = a.stdout.readline()
            assert b'a=candidate:' in line
            b.stdin.write(line)
            b.stdin.flush()
        with capture.accept()[0] as c:
            assert viewer.stdout.read(1) == b'\x01'
            for size in (65582,256,12345):
                msg = b'h264' if size==65582 else b''
                msg += struct.pack('>QI',1<<61,size)+os.urandom(size)
                c.sendall(msg)
                assert viewer.stdout.read(len(msg)) == msg
                print('Verified', size, 'bytes')
    finally:
        for p in (viewer,source):
            p.kill()
            p.wait()
