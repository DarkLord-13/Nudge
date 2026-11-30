package com.example.nudge.notification;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.Map;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

/**
 * HTTP data for a notification request.
 *
 * <p>Bean validation checks these fields before {@link AcceptService} processes the request.
 *
 * @param channel delivery channel
 * @param to recipient address or phone number
 * @param priority requested priority: {@code HIGH}, {@code NORMAL}, or {@code LOW}
 * @param template name of the template to render
 * @param version template version number; {@code null} uses the live version
 * @param variables template values
 * @param sender verified sender identity, or {@code null} to use the default
 */
public record CreateNotificationRequest(
        @NotNull Channel channel,

        @NotBlank @Size(max = 320) String to,

        Priority priority,

        @NotBlank @Size(max = 255) String template,

        @Min(1) Integer version,

        @ValidTemplateVariables Map<String, String> variables,

        @Size(max = 320) String sender) {

    @Documented
    @Constraint(validatedBy = TemplateVariablesValidator.class)
    @Target({ElementType.FIELD, ElementType.RECORD_COMPONENT, ElementType.PARAMETER})
    @Retention(RetentionPolicy.RUNTIME)
    public @interface ValidTemplateVariables {
        String message() default "Template variable names and values must be valid.";

        Class<?>[] groups() default {};

        Class<? extends Payload>[] payload() default {};
    }

    public static class TemplateVariablesValidator implements ConstraintValidator<ValidTemplateVariables, Map<String, String>> {
        @Override
        public boolean isValid(Map<String, String> variables, ConstraintValidatorContext context) {
            if (variables == null) {
                return true;
            }

            return variables.entrySet().stream().allMatch(entry ->
                    entry.getKey() != null
                            && !entry.getKey().isBlank()
                            && entry.getValue() != null
                            && entry.getValue().length() <= 1000);
        }
    }
}
