package com.example.nudge.callback;

import com.example.nudge.persistence.InboxEventRepository;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Persists a verified callback batch atomically; provider retries cannot create duplicate events. */
@Service
public class CallbackInboxService {
    private final InboxEventRepository inbox;

    public CallbackInboxService(InboxEventRepository inbox) {
        this.inbox = inbox;
    }

    @Transactional
    public void store(String source, Map<String, JsonNode> events) {
        events.forEach((eventId, payload) -> inbox.addIfAbsent(source, eventId, payload.toString()));
    }
}
