package io.github.tcpprobe.web.validation;

import io.github.tcpprobe.common.HostValidator;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;

public class ValidHostValidator implements ConstraintValidator<ValidHost, String> {

    @Override
    public boolean isValid(String value, ConstraintValidatorContext context) {
        // Null/blank is handled by @NotBlank so the error message stays specific.
        return value == null || HostValidator.isValid(value);
    }
}
