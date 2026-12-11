package com.tongji.is3.poc.duty;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.is3.poc.common.PlatformException;
import jakarta.mail.MessagingException;
import jakarta.mail.SendFailedException;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;

@Component
public class NotificationChannels {
    private static final Set<String> KINDS = Set.of("smtp","webhook","sms");
    private static final Set<String> WEBHOOK_FORMATS = Set.of("json","wecom","feishu","dingtalk");
    private static final int MAX_RESPONSE = 16 * 1024;
    private final Map<Key, Config> channels;
    private final ObjectMapper json;

    public NotificationChannels(ObjectMapper json, @Value("${is3.notifications.channels:[]}") String config) {
        this.json = json;
        var loaded = new HashMap<Key, Config>();
        try {
            var values = json.readValue(config.isBlank() ? "[]" : config, new TypeReference<List<Config>>() {});
            for (var value : values) {
                validate(value);
                if (loaded.putIfAbsent(new Key(value.projectId(),value.channelId()),value) != null) throw new IllegalArgumentException();
            }
        } catch (RuntimeException | JsonProcessingException | MessagingException invalid) {
            throw new IllegalArgumentException("正式通知渠道配置无效，请核对运行环境中的配置项");
        }
        this.channels = Map.copyOf(loaded);
    }

    List<Available> available(String project) {
        var found = new ArrayList<Available>();
        channels.values().stream().filter(channel -> channel.projectId().equals(project))
            .sorted(java.util.Comparator.comparing(Config::channelId))
            .forEach(channel -> found.add(new Available(channel.channelId(), channel.label(), channel.kind())));
        return found;
    }

    String fingerprint(String project, String channelId, String kind) {
        var channel = channels.get(new Key(project, channelId));
        if (channel == null || !channel.kind().equals(kind)) {
            throw new PlatformException(409, "CHANNEL_UNAVAILABLE", "该工程没有可用的指定正式渠道");
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(channel)));
        } catch (NoSuchAlgorithmException | JsonProcessingException failure) {
            throw new IllegalStateException("无法校验正式通知渠道配置");
        }
    }

    Outcome send(Message message, String channelId, String kind, String approvedFingerprint) {
        try {
            if (!fingerprint(message.projectId(),channelId,kind).equals(approvedFingerprint)) {
                return new Outcome("failed","CHANNEL_CHANGED");
            }
            var channel = channels.get(new Key(message.projectId(),channelId));
            return "smtp".equals(kind) ? email(channel, message) : http(channel, message);
        } catch (PlatformException unavailable) {
            return new Outcome("failed","CHANNEL_UNAVAILABLE");
        }
    }

    private Outcome email(Config channel, Message input) {
        Properties options = new Properties();
        options.setProperty("mail.smtp.host", channel.endpoint());
        options.setProperty("mail.smtp.port", String.valueOf(channel.port()));
        options.setProperty("mail.smtp.connectiontimeout", "4500");
        options.setProperty("mail.smtp.timeout", "4500");
        options.setProperty("mail.smtp.writetimeout", "4500");
        options.setProperty("mail.smtp.ssl.checkserveridentity", "true");
        options.setProperty("mail.smtp.quitwait", "false");
        options.setProperty("mail.smtp.sendpartial", "false");
        options.setProperty("mail.smtp.auth", Boolean.toString(channel.username() != null));
        String security = channel.security() == null ? "starttls" : channel.security();
        options.setProperty("mail.smtp.starttls.enable", Boolean.toString("starttls".equals(security)));
        options.setProperty("mail.smtp.starttls.required", Boolean.toString("starttls".equals(security)));
        options.setProperty("mail.smtp.ssl.enable", Boolean.toString("tls".equals(security)));
        try {
            var session = Session.getInstance(options);
            var outgoing = new MimeMessage(session);
            outgoing.setFrom(new InternetAddress(channel.sender(), true));
            outgoing.setRecipient(jakarta.mail.Message.RecipientType.TO, new InternetAddress(channel.recipient(),true));
            outgoing.setSubject("iS3 · " + input.publicationId(), StandardCharsets.UTF_8.name());
            outgoing.setText(input.content(), StandardCharsets.UTF_8.name());
            outgoing.setHeader("X-IS3-Delivery-Id", input.deliveryId().toString());
            Transport.send(outgoing, channel.username(), channel.password());
            return new Outcome("accepted","SMTP_ACCEPTED");
        } catch (SendFailedException rejected) {
            return rejected.getValidSentAddresses() != null && rejected.getValidSentAddresses().length > 0
                ? new Outcome("indeterminate","SMTP_RESULT_UNCERTAIN") : new Outcome("failed","SMTP_REJECTED");
        } catch (MessagingException error) {
            return unreachable(error) ? new Outcome("failed","CHANNEL_UNREACHABLE") :
                new Outcome("indeterminate","SMTP_RESULT_UNCERTAIN");
        }
    }

    private Outcome http(Config channel, Message input) {
        var time = Timeout.ofSeconds(5);
        var sockets = ConnectionConfig.custom().setConnectTimeout(time).setSocketTimeout(time).build();
        var manager = PoolingHttpClientConnectionManagerBuilder.create().setDefaultConnectionConfig(sockets).build();
        var request = RequestConfig.custom().setConnectionRequestTimeout(time).setResponseTimeout(time).build();
        try (var client = HttpClients.custom().setConnectionManager(manager).setDefaultRequestConfig(request)
            .disableRedirectHandling().disableAutomaticRetries().build()) {
            var send = new HttpPost(URI.create(channel.endpoint()));
            if (channel.headers() != null) channel.headers().forEach(send::setHeader);
            send.setHeader("Idempotency-Key", input.deliveryId().toString());
            send.setEntity(new ByteArrayEntity(json.writeValueAsBytes(payload(channel,input)), ContentType.APPLICATION_JSON));
            return client.execute(send, response -> {
                var status = response.getCode();
                if (status >= 500) return new Outcome("indeterminate","HTTP_" + status);
                if (status < 200 || status >= 300) return new Outcome("failed","HTTP_" + status);
                if ("webhook".equals(channel.kind()) && !"json".equals(format(channel))) {
                    if (response.getEntity() == null) return new Outcome("indeterminate","WEBHOOK_REPLY_MISSING");
                    try (var stream = response.getEntity().getContent()) {
                        var bytes = stream.readNBytes(MAX_RESPONSE + 1);
                        if (bytes.length > MAX_RESPONSE) return new Outcome("indeterminate","WEBHOOK_REPLY_TOO_LARGE");
                        return providerResult(channel, json.readTree(bytes));
                    }
                }
                return new Outcome("accepted","HTTP_" + status);
            });
        } catch (IOException error) {
            return unreachable(error) ? new Outcome("failed","CHANNEL_UNREACHABLE") :
                new Outcome("indeterminate","WEBHOOK_RESULT_UNCERTAIN");
        }
    }

    private static Outcome providerResult(Config channel, JsonNode data) {
        if (data == null) return new Outcome("indeterminate","WEBHOOK_REPLY_MISSING");
        var code = "feishu".equals(format(channel)) ? data.path("code") : data.path("errcode");
        if (code.isMissingNode() && "feishu".equals(format(channel))) code = data.path("StatusCode");
        if (!code.canConvertToInt()) return new Outcome("indeterminate","WEBHOOK_REPLY_INVALID");
        return code.asInt() == 0 ? new Outcome("accepted","WEBHOOK_ACCEPTED") : new Outcome("failed","WEBHOOK_REJECTED");
    }

    private static Map<String, ?> payload(Config channel, Message input) {
        if ("sms".equals(channel.kind())) return Map.of("to",channel.recipient(),"message",input.content(),
            "deliveryId",input.deliveryId().toString());
        return switch (format(channel)) {
            case "wecom", "dingtalk" -> Map.of("msgtype","text","text",Map.of("content",input.content()));
            case "feishu" -> Map.of("msg_type","text","content",Map.of("text",input.content()));
            default -> Map.of("deliveryId",input.deliveryId().toString(),"publicationId",input.publicationId(),
                "projectId",input.projectId(),"version",input.version(),"content",input.content());
        };
    }

    private static void validate(Config value) throws MessagingException {
        if (value == null || !code(value.projectId()) || !code(value.channelId()) || value.kind() == null
            || !KINDS.contains(value.kind()) || value.label() == null || value.label().isBlank() || value.label().length() > 120
            || value.endpoint() == null || value.endpoint().isBlank()) throw new IllegalArgumentException();
        if ("smtp".equals(value.kind())) {
            if (!value.endpoint().matches("[A-Za-z0-9][A-Za-z0-9.-]*") || value.port() == null
                || value.port() < 1 || value.port() > 65535 || value.sender() == null || value.recipient() == null
                || value.security() != null && !Set.of("plain","starttls","tls").contains(value.security())
                || (value.username() == null) != (value.password() == null)) throw new IllegalArgumentException();
            new InternetAddress(value.sender(),true).validate();
            new InternetAddress(value.recipient(),true).validate();
        } else {
            var url = URI.create(value.endpoint());
            boolean scheme = "https".equalsIgnoreCase(url.getScheme())
                || Boolean.TRUE.equals(value.allowHttp()) && "http".equalsIgnoreCase(url.getScheme());
            if (!scheme || url.getHost() == null || url.getFragment() != null || url.getUserInfo() != null) {
                throw new IllegalArgumentException();
            }
            if ("webhook".equals(value.kind()) && !WEBHOOK_FORMATS.contains(format(value))
                || "sms".equals(value.kind()) && (value.recipient() == null || !value.recipient().matches("\\+?[0-9]{5,20}"))) {
                throw new IllegalArgumentException();
            }
            if (value.headers() != null) {
                value.headers().forEach((name, header) -> {
                    if (name == null || !name.matches("[A-Za-z][A-Za-z0-9-]*") || header == null
                        || header.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException();
                });
            }
        }
    }

    private static boolean code(String value) { return value != null && value.matches("[A-Za-z0-9][A-Za-z0-9._~-]{0,127}"); }
    private static String format(Config value) { return value.format() == null ? "json" : value.format(); }

    private static boolean unreachable(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConnectException || cause instanceof UnknownHostException) return true;
        }
        return false;
    }

    record Available(String channelId, String label, String kind) {}
    record Message(String projectId, String publicationId, String version, UUID deliveryId, String content) {}
    record Outcome(String state, String resultCode) {}
    private record Config(String projectId, String channelId, String label, String kind, String endpoint, String format,
                          Map<String,String> headers, String sender, String recipient, Integer port, String security,
                          String username, String password, Boolean allowHttp) {}
    private record Key(String projectId, String channelId) {}
}
