#!/usr/bin/env bash
# Host smoke test. Substitute only Android's abstract socket and the viewer.
set -euo pipefail
src="$(cd "$(dirname "$0")"/../android/src/local/tablet/companion && pwd)"
platform="${ANDROID_HOME:?}/platforms/android-35/android.jar"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"
cat > LocalSocket.java <<'JAVA'
package android.net;
import java.io.*;
public class LocalSocket implements Closeable {
 public LocalSocket(){}
 public void connect(LocalSocketAddress a) throws IOException {}
 public InputStream getInputStream(){
   java.nio.ByteBuffer data = java.nio.ByteBuffer.allocate(2097169);
   data.putLong(Long.MIN_VALUE | 720).putInt(1280);
   data.position(1048573);
   data.putLong(Long.MIN_VALUE | 1280).putInt(720);
   return new ByteArrayInputStream(data.array());
 }
 public void close(){}
}
JAVA
cat > LocalSocketAddress.java <<'JAVA'
package android.net;
public class LocalSocketAddress {
 public enum Namespace {ABSTRACT}
 public LocalSocketAddress(String a,Namespace b){}
}
JAVA
javac -cp "$platform" -d . Local*.java "$src"/{TcpVideoRelay,TcpAudioRelay,Link,AudioInvite}.java
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes -keyout k -out c -subj /CN=test
python3 - "$platform" <<'PY'
import sys,struct
import os,hashlib,ssl,socket,subprocess
ctx=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
ctx.load_cert_chain('c','k')
pin=hashlib.sha256(ssl.PEM_cert_to_DER_cert(open('c').read())).hexdigest()
expected = bytearray(2097169)
struct.pack_into('>QI',expected,0,(1<<63)|720,1280)
struct.pack_into('>QI',expected,1048573,(1<<63)|1280,720)
for mode in ['valid','wrong-pin','reject-ticket']:
 p=subprocess.Popen(['java','-cp','.:'+sys.argv[1],'local.tablet.companion.TcpVideoRelay','abcd1234'],stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.PIPE)
 ticket=os.urandom(32)
 p.stdin.write((pin if mode!='wrong-pin' else '0'*64).encode()+b'\n'+ticket)
 p.stdin.flush()
 port=int.from_bytes(p.stdout.read(4),'big')
 if not port: raise Exception(p.stderr.read())
 try:
  with ctx.wrap_socket(socket.create_connection(('127.0.0.1',port),15),server_side=True) as tls:
   data=tls.makefile('rb')
   assert data.read(32)==ticket and mode!='wrong-pin'
   tls.sendall(bytes([mode=='valid']))
   if mode=='valid': assert int.from_bytes(data.read(4),'big')>0
   assert data.read()==(b'\1'+expected if mode=='valid' else b'')
 except ssl.SSLError:
  assert mode=='wrong-pin'
 if mode!="wrong-pin": data.close()
 assert (p.wait(timeout=12)==0)==(mode!='wrong-pin'),p.stderr.read()
 print(mode,'passed')
PY
