"""Run with python3 smoke.py <host-binary> on Linux."""
import threading
import json, os, socket, struct, subprocess, sys, signal

signal.alarm(15)
ip = os.environ.get('RTC_TEST_IP', '127.0.0.1')
ident = os.urandom(4).hex()
for args, expected in [
    (['0.0.0.0'], b'RTC_ERROR address address-unavailable'),
    ([ip, ident], b'RTC_ERROR parse failed'),
]:
    failed = subprocess.run([sys.argv[1], *args], input=b'invalid-private-sdp\n',
                            capture_output=True, timeout=4)
    assert failed.returncode == 2 and failed.stdout.strip() == expected
    assert b'invalid-private-sdp' not in failed.stderr
with socket.socket(socket.AF_UNIX) as capture:
    capture.bind('\0scrcpy_' + ident)
    capture.listen()
    def peer(*args):
        return subprocess.Popen([sys.argv[1], ip, *args], stdin=subprocess.PIPE, stdout=subprocess.PIPE)
    source, viewer = peer(ident), peer()
    try:
        for a,b in [(viewer,source),(source,viewer)]:
            line = a.stdout.readline()
            candidates = [s.split() for s in json.loads(line)['sdp'].splitlines()
                          if s.startswith('a=candidate:')]
            # Pion can advertise two components on the same socket.
            assert candidates and all(c[2] == 'udp' and c[4] == ip and c[7] == 'host'
                                      for c in candidates)
            assert len({c[5] for c in candidates}) == 1
            b.stdin.write(line)
            b.stdin.flush()
        with capture.accept()[0] as c:
            assert viewer.stdout.read(1) == b'\x01'
            for index, size in enumerate((65582,256,12345,3145728,78901)):
                msg = b'h264' if size==65582 else b''
                width, height = (720,1280) if index % 2 else (1280,720)
                msg += struct.pack('>QI', (1<<63) | width, height)
                msg += struct.pack('>QI',1<<61,size)+os.urandom(size)
                writer = threading.Thread(target=c.sendall, args=(msg,))
                writer.start()
                assert viewer.stdout.read(len(msg)) == msg
                writer.join()
                print('Verified', size, 'bytes')
    finally:
        for p in (viewer,source):
            p.kill()
            p.wait()
