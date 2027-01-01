// Local experiment. Exchange SDP over the already authenticated ADB pipe.
// The viewer dials the source via ICE. No public STUN or TURN servers.
package main

import (
	"bufio"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"os"
	"time"

	"github.com/pion/ice/v4"
	"github.com/pion/webrtc/v4"
)

func check(err error) {
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}
func pipe(dc *webrtc.DataChannel, r io.Reader) {
	send := func(b []byte) {
		for len(b) > 0 {
			n := min(len(b), 16000)
			check(dc.Send(b[:n]))
			b = b[n:]
		}
	}
	read := func(n int) []byte {
		b := make([]byte, n)
		_, err := io.ReadFull(r, b)
		check(err)
		return b
	}
	send(read(4))
	// Keep decoder configuration and rotation headers. Once the queue is
	// overloaded, skip dependent pictures until a clean keyframe arrives.
	skip := false
	for {
		header := read(12)
		if header[0]&128 != 0 {
			send(header)
			continue
		}
		size := binary.BigEndian.Uint32(header[8:])
		if size == 0 || size > 8388608 {
			os.Exit(1)
		}
		frame := read(int(size))
		if dc.BufferedAmount() > 512*1024 {
			os.Exit(1)
		}
		if header[0]&64 == 0 {
			if dc.BufferedAmount() > 96000 {
				skip = true
			}
			if skip && header[0]&32 == 0 {
				continue
			}
			skip = false
		}
		send(header)
		send(frame)
	}
}
func main() {
	if len(os.Args) < 2 {
		return
	}
	source := len(os.Args) == 3
	timer := time.AfterFunc(9*time.Second, func() { os.Exit(1) })
	udp, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.ParseIP(os.Args[1])})
	check(err)
	se := webrtc.SettingEngine{}
	se.SetIncludeLoopbackCandidate(true)
	se.SetNetworkTypes([]webrtc.NetworkType{webrtc.NetworkTypeUDP4})
	se.SetICEUDPMux(ice.NewUDPMuxDefault(ice.UDPMuxParams{UDPConn: udp}))
	se.SetICETimeouts(3*time.Second, 6*time.Second, time.Second)
	pc, err := webrtc.NewAPI(webrtc.WithSettingEngine(se)).NewPeerConnection(webrtc.Configuration{})
	check(err)
	defer pc.Close()
	pc.OnConnectionStateChange(func(s webrtc.PeerConnectionState) {
		if s == webrtc.PeerConnectionStateConnected {
			timer.Stop()
		}
		if s == webrtc.PeerConnectionStateFailed || s == webrtc.PeerConnectionStateClosed {
			os.Exit(1)
		}
	})
	input := bufio.NewReader(os.Stdin)
	receive := func() {
		line, e := input.ReadBytes('\n')
		check(e)
		var desc webrtc.SessionDescription
		check(json.Unmarshal(line, &desc))
		check(pc.SetRemoteDescription(desc))
	}
	publish := func(desc webrtc.SessionDescription, e error) {
		check(e)
		done := webrtc.GatheringCompletePromise(pc)
		check(pc.SetLocalDescription(desc))
		<-done
		check(json.NewEncoder(os.Stdout).Encode(pc.LocalDescription()))
	}
	if source {
		pc.OnDataChannel(func(dc *webrtc.DataChannel) {
			dc.OnOpen(func() {
				var c net.Conn
				for i := 0; i < 60; i++ {
					c, err = net.Dial("unix", "@scrcpy_"+os.Args[2])
					if err == nil {
						break
					}
					time.Sleep(50 * time.Millisecond)
				}
				check(err)
				defer c.Close()
				check(dc.Send([]byte{1}))
				pipe(dc, c)
			})
		})
		receive()
		publish(pc.CreateAnswer(nil))
	} else {
		dc, e := pc.CreateDataChannel("video", nil)
		check(e)
		dc.OnMessage(func(m webrtc.DataChannelMessage) { _, e := os.Stdout.Write(m.Data); check(e) })
		publish(pc.CreateOffer(nil))
		receive()
	}
	// Parent closing stdin tears down the peer even when capture is idle.
	input.ReadByte()
}
