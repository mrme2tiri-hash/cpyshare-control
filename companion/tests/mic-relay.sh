#!/usr/bin/env bash
# Real TLS and microphone client, redirect Android network selection to loopback.
set -euo pipefail
src="$(cd "$(dirname "$0")"/../android/src/local/tablet/companion && pwd)"
platform="$ANDROID_HOME/platforms/android-35/android.jar"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"
cat > Check.java <<'JAVA'
package local.tablet.companion;
import java.net.*;
import java.io.*;
import java.util.concurrent.*;
class ShareNetwork {
 static void connect(android.content.Context app,Socket socket,InetAddress address,int port,int timeout) throws IOException {
  socket.connect(new InetSocketAddress("127.0.0.1",port),timeout);
 }
 static String reason(Throwable e){return e.getClass().getSimpleName();}
}
class LivePcm { static final int BLOCK_BYTES=512; }
class Check {
 public static void main(String[] args) throws Exception {
  AudioInvite ticket=new AudioInvite("cpy1/192.168.1.1/"+args[0]+"/"+args[1]+"/"+"a".repeat(32));
  try(MicLink link=new MicLink(ticket)){
   DataInputStream stream=link.connect(null,ticket,true);
   if (!link.raw) throw new AssertionError();
   BlockingQueue<String> ended=new LinkedBlockingQueue<>();
   link.start(stream,ended::offer);
   byte[] media=new byte[512];
   for(int i=0;i<100 && media[0]==0;i++){Thread.sleep(10); link.mix(media,100,100);}
   if(media[0]!=42) throw new AssertionError("no mixed voice");
   String why=ended.poll(4,TimeUnit.SECONDS);
   if(why==null || !why.contains("blocks=16 ")) throw new AssertionError(why);
   System.out.println(why);
  }
 }
}
JAVA
javac -cp "$platform" -d . Check.java "$src"/{MicLink,OpusInput,AudioInvite,Link,SenderMix}.java
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes -keyout k -out c -subj /CN=test
python3 - "$platform" <<'PY'
import hashlib,socket,ssl,subprocess,sys
ctx=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
ctx.load_cert_chain('c','k')
ctx.set_alpn_protocols(['cpyshare-mic-pcm/1','cpyshare-mic/1'])
pin=hashlib.sha256(ssl.PEM_cert_to_DER_cert(open('c').read())).hexdigest()
with socket.socket() as server:
 server.bind(('127.0.0.1',0))
 server.listen()
 server.settimeout(20)
 for _ in range(2):
  process=subprocess.Popen(['java','-cp','.:'+sys.argv[1],'local.tablet.companion.Check',str(server.getsockname()[1]),pin])
  with ctx.wrap_socket(server.accept()[0],server_side=True) as tls:
   assert tls.selected_alpn_protocol()=='cpyshare-mic-pcm/1'
   assert tls.recv(128)==b'cpy1 '+b'a'*32+b'\n'
   tls.sendall(b'PCM1'+b'\x2a\0'*4096)
  assert process.wait(timeout=10)==0
PY
