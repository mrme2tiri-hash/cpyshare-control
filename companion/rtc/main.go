// Local experiment. Exchange SDP over the already authenticated ADB pipe.
// The viewer dials the source via ICE. No public STUN or TURN servers.
package main

import (
	"bufio"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"strings"
	"syscall"
	"time"

	"github.com/pion/ice/v4"
	"github.com/pion/transport/v3/stdnet"
	"github.com/pion/webrtc/v4"
)

// Before SDP, either send a description or a short diagnostic. Never
// forward raw errors containing private addresses or session credentials.
func setup(stage string, err error) {
	if err == nil {
		return
	}
	cause := "failed"
	switch {
	case errors.Is(err, os.ErrPermission):
		cause = "permission"
	case errors.Is(err, syscall.EADDRNOTAVAIL):
		cause = "address-unavailable"
	case errors.Is(err, syscall.EAFNOSUPPORT):
		cause = "unsupported"
	case errors.Is(err, io.EOF):
		cause = "eof"
	}
	fmt.Fprintln(os.Stdout, "RTC_ERROR", stage, cause)
	os.Exit(2)
}

func check(err error) {
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}
func pipe(dc *webrtc.DataChannel, r io.Reader) {
	// The channel is ordered and reliable. Pause capture reads when the
	// queue fills instead of discarding H.264 dependencies or exiting.
	const high = 4 << 20
	const low = 512 << 10
	drained := make(chan struct{}, 1)
	dc.SetBufferedAmountLowThreshold(low)
	dc.OnBufferedAmountLow(func() {
		select {
		case drained <- struct{}{}:
		default:
		}
	})
	buf := make([]byte, 16000)
	for {
		n, err := r.Read(buf)
		if n > 0 {
			for dc.BufferedAmount()+uint64(n) > high {
				select {
				case <-drained:
				case <-time.After(5 * time.Second):
					if dc.BufferedAmount() > low {
						os.Exit(4)
					}
				}
			}
			check(dc.Send(buf[:n]))
		}
		check(err)
	}
}
func main() {
	if len(os.Args) < 2 {
		return
	}
	source := len(os.Args) == 3
	timer := time.AfterFunc(9*time.Second, func() { os.Exit(3) })
	ip := net.ParseIP(os.Args[1]).To4()
	if ip == nil || ip.IsUnspecified() {
		setup("address", syscall.EADDRNOTAVAIL)
	}
	udp, err := net.ListenUDP("udp4", &net.UDPAddr{IP: ip})
	setup("bind", err)
	_ = udp.SetReadBuffer(16 << 20)
	_ = udp.SetWriteBuffer(16 << 20)
	se := webrtc.SettingEngine{}
	se.SetSCTPMaxReceiveBufferSize(16 << 20)
	// Use just the explicitly bound candidate. The default stdnet.NewNet
	// enumerates interfaces via netlink, which Android may deny to apps.
	bound := &stdnet.Net{}
	se.SetNet(bound)
	se.SetICEMulticastDNSMode(ice.MulticastDNSModeDisabled)
	se.SetIncludeLoopbackCandidate(true)
	se.SetNetworkTypes([]webrtc.NetworkType{webrtc.NetworkTypeUDP4})
	se.SetICEUDPMux(ice.NewUDPMuxDefault(ice.UDPMuxParams{UDPConn: udp, Net: bound}))
	se.SetICETimeouts(3*time.Second, 6*time.Second, time.Second)
	pc, err := webrtc.NewAPI(webrtc.WithSettingEngine(se)).NewPeerConnection(webrtc.Configuration{})
	setup("peer", err)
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
		setup("signal", e)
		var desc webrtc.SessionDescription
		setup("parse", json.Unmarshal(line, &desc))
		setup("remote", pc.SetRemoteDescription(desc))
	}
	publish := func(desc webrtc.SessionDescription, e error) {
		setup("description", e)
		done := webrtc.GatheringCompletePromise(pc)
		setup("local", pc.SetLocalDescription(desc))
		<-done
		if !strings.Contains(pc.LocalDescription().SDP, "a=candidate:") {
			setup("candidate", syscall.EADDRNOTAVAIL)
		}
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
		setup("channel", e)
		dc.OnMessage(func(m webrtc.DataChannelMessage) { _, e := os.Stdout.Write(m.Data); check(e) })
		publish(pc.CreateOffer(nil))
		receive()
	}
	// Parent closing stdin tears down the peer even when capture is idle.
	input.ReadByte()
}
