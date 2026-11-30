package com.example.nudge.template;

import com.example.nudge.common.ApiException;
import com.example.nudge.persistence.TemplateVersion;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.samskivert.mustache.Mustache;
import com.samskivert.mustache.MustacheException;
import java.util.Arrays;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import com.example.nudge.persistence.Template;

/** Validates the exact variable set and escapes HTML only in the HTML body. */
@Component
public class TemplateRenderer {
    private final ObjectMapper objectMapper;

    public TemplateRenderer(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public String render(TemplateVersion template, Map<String, String> provided, String channel) {
        Map<String, String> variables = provided == null ? Map.of() : provided;
        var required = Arrays.asList(template.getVariables());
        for (String name : required) {
            if (!variables.containsKey(name)) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "TEMPLATE_VARIABLE_MISSING",
                        "Template requires variable " + name + ".");
            }
        }
        for (var variable : variables.entrySet()) {
            if (!required.contains(variable.getKey()) || variable.getValue() == null || variable.getValue().length() > 1000) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                        "Template variable names or values are invalid.");
            }
        }
        String text = renderPart(template.getTextBody(), variables, false);
        if ("SMS".equals(channel) && text.length() > 1600) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Rendered SMS body exceeds 1,600 characters.");
        }
        try {
            return objectMapper.writeValueAsString(Map.of(
                    "subject", renderPart(template.getSubject(), variables, false),
                    "text", text,
                    "html", renderPart(template.getHtmlBody(), variables, true)));
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Unable to serialize rendered content", exception);
        }
    }

    private String renderPart(String source, Map<String, String> variables, boolean html) {
        if (source == null) {
            return "";
        }
        try {
            return Mustache.compiler().escapeHTML(html).compile(source).execute(variables);
        } catch (MustacheException exception) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "TEMPLATE_RENDER_ERROR", "Template could not be rendered.");
        }
    }
}
