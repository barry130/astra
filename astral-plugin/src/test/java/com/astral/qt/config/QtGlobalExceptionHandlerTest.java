package com.astral.qt.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.astral.common.exception.BusinessException;
import org.junit.jupiter.api.Test;

class QtGlobalExceptionHandlerTest {
    private final QtGlobalExceptionHandler handler = new QtGlobalExceptionHandler();

    @Test
    void permissionAndAuthenticationErrorsPreserveTheirUnifiedSemantics() {
        String[] codes = {"COMMON005", "AUTH001", "AUTH008", "PLUGIN002"};
        int[] expected = {403, 401, 429, 300};
        for (int i = 0; i < codes.length; i++) {
            var result = handler.handleBusinessException(new BusinessException(codes[i]));
            assertEquals(expected[i], result.getCode());
            assertEquals(codes[i], result.getErrorCode());
        }
        var explicit = handler.handleBusinessException(BusinessException.of(320, "invalid payload"));
        assertEquals(320, explicit.getCode());
        assertNull(explicit.getErrorCode());
    }
}
