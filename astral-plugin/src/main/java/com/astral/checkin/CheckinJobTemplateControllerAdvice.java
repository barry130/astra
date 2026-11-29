package com.astral.checkin;

import com.astral.checkin.CheckinJobTemplateService.ApplyConflictException;
import com.astral.common.result.Result;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Maps whole-batch apply conflicts onto the standard failure body; only handlers build failure responses. */
@RestControllerAdvice(assignableTypes = CheckinJobTemplateController.class)
public class CheckinJobTemplateControllerAdvice {
    @ExceptionHandler(ApplyConflictException.class)
    @ResponseStatus(HttpStatus.OK)
    public Result<Map<String, Object>> conflict(ApplyConflictException error) {
        return new Result<>(
                300,
                "CHECKIN_APPLY_TARGET_CONFLICT",
                error.getMessage(),
                Map.of("conflicts", List.copyOf(error.conflicts())));
    }
}
