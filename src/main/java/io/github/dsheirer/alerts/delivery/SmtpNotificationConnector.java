package io.github.dsheirer.alerts.delivery;

import io.github.dsheirer.alerts.NotificationDestination;
import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.eclipse.angus.mail.smtp.SMTPAddressFailedException;
import org.eclipse.angus.mail.smtp.SMTPSendFailedException;
import java.util.Date;
import java.util.Properties;
import java.util.function.Supplier;

/** Plain-text email through the operator's SMTP server, one durable delivery per recipient. */
public final class SmtpNotificationConnector implements NotificationConnector
{
    private final Supplier<NotificationConnectorSettings.Smtp> mSettings;
    public SmtpNotificationConnector(Supplier<NotificationConnectorSettings.Smtp> settings) { mSettings = settings; }
    @Override public String id() { return "smtp"; }

    @Override public Result send(Message message, NotificationDestination destination) throws Exception
    {
        var settings = mSettings.get();
        var target = (NotificationDestination.Email)destination.target();
        NotificationConnectorSettings.validateEmail(target.address());
        Properties properties = new Properties();
        properties.setProperty("mail.smtp.connectiontimeout", "5000");
        properties.setProperty("mail.smtp.timeout", "10000");
        properties.setProperty("mail.smtp.writetimeout", "10000");
        properties.setProperty("mail.smtp.ssl.checkserveridentity", "true");
        properties.setProperty("mail.smtp.starttls.enable", Boolean.toString("starttls".equals(settings.security())));
        properties.setProperty("mail.smtp.starttls.required", Boolean.toString("starttls".equals(settings.security())));
        properties.setProperty("mail.smtp.ssl.enable", Boolean.toString("tls".equals(settings.security())));
        properties.setProperty("mail.smtp.auth", Boolean.toString(!settings.username().isEmpty()));
        Session session = Session.getInstance(properties);
        MimeMessage email = new MimeMessage(session)
        {
            @Override protected void updateMessageID() throws MessagingException
            {
                setHeader("Message-ID", "<" + message.id() + "@vce.notification>");
            }
        };
        email.setFrom(new InternetAddress(settings.fromAddress(), settings.fromName(), "UTF-8"));
        email.setRecipient(jakarta.mail.Message.RecipientType.TO, new InternetAddress(target.address(), true));
        email.setSubject(message.title().replace('\r', ' ').replace('\n', ' '), "UTF-8");
        email.setSentDate(new Date(message.createdAtMs()));
        email.setText(message.body() + (message.url().isEmpty() ? "" : "\n\n" + message.url()), "UTF-8");
        Transport transport = session.getTransport("smtp");
        try
        {
            transport.connect(settings.host(), settings.port(), settings.username().isEmpty() ? null : settings.username(),
                settings.username().isEmpty() ? null : settings.password());
            transport.sendMessage(email, email.getAllRecipients());
            return Result.accepted();
        }
        catch(AuthenticationFailedException ignored) { return Result.failed("SMTP sign-in failed. Check the username and password or app password."); }
        catch(MessagingException exception)
        {
            for(Exception current = exception; current != null; current = current instanceof MessagingException m ? m.getNextException() : null)
            {
                int code = current instanceof SMTPAddressFailedException a ? a.getReturnCode() : current instanceof SMTPSendFailedException s ? s.getReturnCode() : 0;
                if(code >= 500) return Result.failed("The SMTP server rejected this email. Check the sender, recipient and server settings.");
            }
            return Result.retry("The email could not be sent. VCE will retry while the alert is current.");
        }
        finally
        {
            // A failed QUIT cannot undo a successful SMTP acceptance.
            try { transport.close(); } catch(MessagingException ignored) { }
        }
    }
}
