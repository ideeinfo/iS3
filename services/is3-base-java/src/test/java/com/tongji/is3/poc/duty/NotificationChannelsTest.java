package com.tongji.is3.poc.duty;

import com.fasterxml.jackson.databind.json.JsonMapper;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class NotificationChannelsTest {
    @Test
    void handsTheMessageToAnSmtpReceiverWithItsDeliveryIdentifier() throws Exception {
        try (var server = new ServerSocket(0,1, InetAddress.getByName("127.0.0.1"));
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            server.setSoTimeout(4500);
            var received = executor.submit(() -> {
                try (var socket = server.accept();
                     var in = new BufferedReader(new InputStreamReader(socket.getInputStream(),StandardCharsets.US_ASCII));
                     var out = new PrintWriter(new OutputStreamWriter(socket.getOutputStream(),StandardCharsets.US_ASCII),true)) {
                    socket.setSoTimeout(4500);
                    out.print("220 is3-receipt ESMTP\r\n"); out.flush();
                    var message = new StringBuilder();
                    boolean content = false;
                    String line;
                    while ((line = in.readLine()) != null) {
                        if (content) {
                            if (".".equals(line)) {
                                out.print("250 Accepted\r\n"); out.flush();
                                return message.toString();
                            }
                            message.append(line).append("\r\n");
                        } else if ("DATA".equals(line)) {
                            content = true;
                            out.print("354 Send content\r\n"); out.flush();
                        } else {
                            out.print("250 OK\r\n"); out.flush();
                        }
                    }
                    return message.toString();
                }
            });
            var config = """
                [{"projectId":"QA","channelId":"EMAIL","label":"邮件验收","kind":"smtp","endpoint":"127.0.0.1",
                  "port":%d,"security":"plain","sender":"is3@sender.invalid","recipient":"duty@receiver.invalid"}]
                """.formatted(server.getLocalPort());
            var channels = new NotificationChannels(JsonMapper.builder().build(),config);
            var id = UUID.randomUUID();
            var outcome = channels.send(new NotificationChannels.Message("QA","WARN-QA","1",id,"水位观测已越限"),
                "EMAIL","smtp",channels.fingerprint("QA","EMAIL","smtp"));
            assertThat(outcome.state()).isEqualTo("accepted");
            var message = new MimeMessage(Session.getInstance(new Properties()),new ByteArrayInputStream(
                received.get(4,TimeUnit.SECONDS).getBytes(StandardCharsets.US_ASCII)));
            assertThat(message.getHeader("X-IS3-Delivery-Id",null)).isEqualTo(id.toString());
            assertThat(message.getAllRecipients()).extracting(Object::toString).containsExactly("duty@receiver.invalid");
            assertThat(message.getContent().toString()).contains("水位观测已越限");
        }
    }
}
