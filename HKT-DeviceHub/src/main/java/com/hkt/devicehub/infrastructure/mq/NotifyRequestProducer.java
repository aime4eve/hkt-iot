package com.hkt.devicehub.infrastructure.mq;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.common.message.MessageConst;
import org.springframework.cloud.stream.function.StreamBridge;
import org.springframework.messaging.Message;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.stereotype.Component;

/**
 * Publishes NOTIFY_REQUEST messages to RocketMQ via the Spring Cloud Stream
 * binder (plan Task 10) — the same producer facility as
 * {@link TelemetryEventPublisher}, different binding. Contract: topic
 * NOTIFY_REQUEST (binding notifyRequest-out-0, destination configurable via
 * {@code devicehub.alarm.notify-topic}), message KEY = eventId (kernel M6
 * idempotency), TAG = severity (the L2 notification center routes by
 * severity, spec §5.6), payload = {@link NotifyRequestMessage} JSON.
 *
 * <p>Failure posture: this method NEVER throws — any transport failure
 * (binder absent, broker down, serialization error) is WARN-logged and
 * answered {@code false} so the caller (AlarmEventPublisher) can degrade to
 * persist-only without touching the command state machine (plan Task 10 red
 * line: the alarm pipeline must never influence commands — Task 4/6 failure
 * isolation precedent).</p>
 */
@Component
@Slf4j
public class NotifyRequestProducer {

    public static final String BINDING = "notifyRequest-out-0";

    private final StreamBridge streamBridge;
    private final ObjectMapper objectMapper;

    public NotifyRequestProducer(StreamBridge streamBridge, ObjectMapper objectMapper) {
        this.streamBridge = streamBridge;
        this.objectMapper = objectMapper;
    }

    /**
     * Sends one NOTIFY_REQUEST message. {@code true} = accepted by the
     * binder; anything else (including every exception path) is
     * WARN-logged and answered {@code false}.
     */
    public boolean publish(NotifyRequestMessage message) {
        try {
            Message<String> m = MessageBuilder
                    .withPayload(toJson(message))
                    .setHeader(MessageConst.PROPERTY_KEYS, message.eventId())
                    .setHeader(MessageConst.PROPERTY_TAGS, message.severity())
                    .setHeader("rocketmq_keys", message.eventId())
                    .setHeader("rocketmq_tags", message.severity())
                    .build();
            boolean sent = streamBridge.send(BINDING, m);
            if (!sent) {
                log.warn("[MQ] NOTIFY_REQUEST publish returned false for event {}", message.eventId());
            }
            return sent;
        } catch (Exception e) {
            log.warn("[MQ] NOTIFY_REQUEST publish failed for event {}: {}",
                    message.eventId(), e.getMessage());
            return false;
        }
    }

    /** Unchecked by contract — {@link #publish} catches everything. */
    private String toJson(NotifyRequestMessage message) throws JsonProcessingException {
        return objectMapper.writeValueAsString(message);
    }
}
