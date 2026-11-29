package com.astral.system.notify;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.when;

import com.astral.dao.entity.SysMailAccount;
import com.astral.dao.mapper.SysMailAccountMapper;
import com.astral.job.api.JobNotificationBridge.Outcome;
import com.astral.system.mail.MailServiceImpl;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.test.util.ReflectionTestUtils;

class ReliableMailDeliveryTest {
    @Test
    void explicitSmtpRejectionIsNotReportedAsAnUnknownSubmission() {
        var accounts = mock(SysMailAccountMapper.class);
        var account = new SysMailAccount();
        account.setId(7L);
        account.setEnabled(1);
        account.setSmtpHost("smtp.example.test");
        account.setSmtpPort(587);
        account.setFromAddr("sender@example.test");
        when(accounts.selectById(7L)).thenReturn(account);
        var service = new MailServiceImpl();
        ReflectionTestUtils.setField(service, "accountMapper", accounts);
        try (var smtp = mockConstruction(JavaMailSenderImpl.class, (sender, context) -> {
            when(sender.createMimeMessage())
                    .thenAnswer(ignored -> new MimeMessage(Session.getInstance(new Properties())));
            doAnswer(call -> {
                        MimeMessage message = call.getArgument(0);
                        var rejected = new org.eclipse.angus.mail.smtp.SMTPSendFailedException(
                                "DATA", 554, "Message rejected", null, null, message.getAllRecipients(), null);
                        throw new MailSendException(java.util.Map.of(message, rejected));
                    })
                    .when(sender)
                    .send(any(MimeMessage.class));
        })) {
            var result = service.sendOnce(7L, "recipient@example.test", "Frozen subject", "Frozen body", "delivery:0");
            assertEquals(Outcome.CONFIRMED_REJECTED, result.outcome());
            assertEquals("REJECTED", result.transportStage());
        }
    }

    @Test
    void timeoutAfterSubmissionPreservesUnknownAndNeverFailsOver() {
        var accounts = mock(SysMailAccountMapper.class);
        var account = new SysMailAccount();
        account.setId(7L);
        account.setEnabled(1);
        account.setSmtpHost("smtp.example.test");
        account.setSmtpPort(587);
        account.setFromAddr("sender@example.test");
        when(accounts.selectById(7L)).thenReturn(account);
        var service = new MailServiceImpl();
        ReflectionTestUtils.setField(service, "accountMapper", accounts);
        var submittedSubjects = new ArrayList<String>();
        try (var smtp = mockConstruction(JavaMailSenderImpl.class, (sender, context) -> {
            when(sender.createMimeMessage())
                    .thenAnswer(ignored -> new MimeMessage(Session.getInstance(new Properties())));
            doAnswer(call -> {
                        MimeMessage message = call.getArgument(0);
                        submittedSubjects.add(message.getSubject());
                        throw new MailSendException("acknowledgment lost", new SocketTimeoutException());
                    })
                    .when(sender)
                    .send(any(MimeMessage.class));
        })) {
            var result = service.sendOnce(7L, "recipient@example.test", "Frozen subject", "Frozen body", "delivery:0");
            assertEquals(Outcome.UNKNOWN, result.outcome());
            assertEquals("SUBMITTED", result.transportStage());
            assertEquals(java.util.List.of("Frozen subject"), submittedSubjects);
        }
    }
}
