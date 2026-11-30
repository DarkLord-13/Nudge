package com.example.nudge.callback;

import jakarta.servlet.http.HttpServletRequest;
import java.security.GeneralSecurityException;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import org.jetbrains.annotations.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Dispatches provider callbacks to a registered provider strategy. */
@RestController
@RequestMapping("/v1/provider-callbacks")
public class CallbackController {
    private final Map<CallbackProvider, CallbackStrategy> strategies;

    public CallbackController(@NotNull List<CallbackStrategy> registeredStrategies) {
        EnumMap<CallbackProvider, CallbackStrategy> strategyMap = new EnumMap<>(CallbackProvider.class);

        for (CallbackStrategy strategy : registeredStrategies) {
            CallbackProvider provider = strategy.provider();

            if (strategyMap.putIfAbsent(provider, strategy) != null) {
                throw new IllegalStateException("Multiple callback strategies for " + provider);
            }
        }

        this.strategies = Map.copyOf(strategyMap);
    }

    @PostMapping("/{provider}")
    public Map<String, String> receive(@PathVariable String provider,
                                       @RequestBody byte[] rawBody,
                                       HttpServletRequest request,
                                       @RequestHeader Map<String, String> headers)
            throws GeneralSecurityException {

        CallbackProvider callbackProvider = CallbackProvider.fromPath(provider);
        CallbackStrategy strategy = strategies.get(callbackProvider);
        if (strategy == null) {
            throw new ResponseStatusException(HttpStatus.NOT_IMPLEMENTED,
                    "Callback provider strategy is not configured.");
        }

        strategy.process(rawBody, request, headers);
        return Map.of("status", "accepted");
    }
}
