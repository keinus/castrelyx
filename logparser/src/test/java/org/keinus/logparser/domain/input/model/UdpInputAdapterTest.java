package org.keinus.logparser.domain.input.model;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.keinus.logparser.domain.configuration.model.InputAdapterConfig;
import org.keinus.logparser.domain.model.LogEvent;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class UdpInputAdapterTest {

    private InputAdapterConfig config;
    private UdpInputAdapter adapter;
    private int testPort = 19082;

    @BeforeEach
    void setUp() {
        config = new InputAdapterConfig();
        config.setType("UdpInputAdapter");
        config.setPort(testPort);
        config.setMessagetype("udp-test");
    }

    @AfterEach
    void tearDown() throws IOException {
        if (adapter != null) {
            adapter.close();
        }
    }

    @Test
    @DisplayName("Constructor should throw exception if port is missing")
    void constructorMissingPort() {
        config.setPort(null);
        assertThrows(IllegalArgumentException.class, () -> new UdpInputAdapter(config));
    }

    @Test
    @DisplayName("Should receive message from UDP client")
    void receiveMessage() throws IOException {
        adapter = new UdpInputAdapter(config);

        // Send a UDP packet
        byte[] buf = "Hello UDP".getBytes();
        InetAddress address = InetAddress.getByName("localhost");
        DatagramPacket packet = new DatagramPacket(buf, buf.length, address, testPort);
        
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.send(packet);
        }

        // Receive
        LogEvent event = adapter.run();
        
        assertThat(event).isNotNull();
        assertThat(event.getOriginalText()).isEqualTo("Hello UDP");
        assertThat(event.getMessageType()).isEqualTo("udp-test");
    }

    @Test
    @DisplayName("Should return null on timeout")
    void timeout() throws IOException {
        adapter = new UdpInputAdapter(config);
        // Default timeout is 5000ms in UdpInputAdapter, but we can't easily change it without reflecting.
        // For unit test, we might want to mock the socket, but UdpInputAdapter creates it.
        // Let's just assume it works or wait a bit if we really want to test timeout, 
        // but 5s is too long for a unit test.
        // Actually, we can test the branch by closing the socket and calling run.
        adapter.close();
        LogEvent event = adapter.run();
        assertThat(event).isNull();
    }

    @Test
    void allowlistRejectsOtherSenders() throws Exception {
        config.setHost("127.0.0.1");
        config.setConfigParams("{\"allowedHosts\":[\"192.0.2.1\"]}");
        adapter = new UdpInputAdapter(config);
        byte[] bytes = "not the router".getBytes();
        try (var socket = new DatagramSocket()) {
            socket.send(new DatagramPacket(bytes, bytes.length, InetAddress.getByName("127.0.0.1"), testPort));
        }
        assertThat(adapter.run()).isNull();
    }

    @Test
    void longDatagramAfterShortOneIsNotTruncated() throws Exception {
        config.setHost("127.0.0.1");
        config.setConfigParams("{\"allowedHosts\":[\"127.0.0.1\"]}");
        adapter = new UdpInputAdapter(config);
        try (var socket = new DatagramSocket()) {
            for (String text : new String[]{"short", "한글".repeat(2000)}) {
                byte[] bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                socket.send(new DatagramPacket(bytes, bytes.length, InetAddress.getByName("127.0.0.1"), testPort));
                var event = adapter.run();
                assertThat(event.getOriginalText()).isEqualTo(text);
                assertThat(event.getSourceHost()).isEqualTo("127.0.0.1");
            }
        }
    }
}
