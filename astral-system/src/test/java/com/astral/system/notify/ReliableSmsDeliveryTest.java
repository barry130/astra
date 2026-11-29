package com.astral.system.notify;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.astral.dao.entity.SysSmsProvider;
import com.astral.dao.entity.SysSmsTemplate;
import com.astral.dao.mapper.SysSmsLogMapper;
import com.astral.dao.mapper.SysSmsProviderMapper;
import com.astral.dao.mapper.SysSmsTemplateMapper;
import com.astral.job.api.JobNotificationBridge.Outcome;
import com.astral.system.notify.sms.SmsProvider;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ReliableSmsDeliveryTest {
    @Test
    void acceptedSmsWithLostAcknowledgmentRemainsUnknownWithoutProviderFailover() {
        var submitted = new ArrayList<String>();
        SmsProvider remote = new SmsProvider() {
            @Override
            public String type() {
                return "FIXTURE";
            }

            @Override
            public void send(
                    SysSmsProvider provider, String phone, String sign, String template, Map<String, String> variables)
                    throws Exception {
                submitted.add(template);
                throw new SocketTimeoutException("remote accepted but reply was lost");
            }
        };
        var providers = mock(SysSmsProviderMapper.class);
        var provider = new SysSmsProvider();
        provider.setId(8L);
        provider.setProviderType("FIXTURE");
        provider.setEnabled(1);
        when(providers.selectById(8L)).thenReturn(provider);
        var templates = mock(SysSmsTemplateMapper.class);
        var template = new SysSmsTemplate();
        template.setId(9L);
        template.setAuditStatus(2);
        template.setProviderTemplateCode("FROZEN_CODE");
        when(templates.selectById(9L)).thenReturn(template);
        var service = new SmsServiceImpl(List.of(remote), providers, templates, mock(SysSmsLogMapper.class));
        var result = service.sendOnce(9L, 8L, "15500000000", "FROZEN_CODE", "Frozen sign", Map.of(), "delivery:0");
        assertEquals(Outcome.UNKNOWN, result.outcome());
        assertEquals(List.of("FROZEN_CODE"), submitted);
    }
}
