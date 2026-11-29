package capacity.test;

import com.astral.checkin.browser.CheckinBrowserGateway;
import com.astral.checkin.browser.ManagedCheckinChrome;
import com.astral.server.AstralApplication;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.support.GenericApplicationContext;

/**
 * Test-only bootstrap for the capacity acceptance child JVMs. This launcher lives outside the
 * {@code com.astral} component scan on purpose: only this class and its wiring companion are copied,
 * by an explicit file list, from test-classes into the node-owned bootstrap directory, so the child
 * classpath is the real application plus exactly these classes - never the whole test tree.
 *
 * <p>The single exact fixture certificate SPKI pin arrives as the first main argument of this
 * instance's JVM. No production code, profile, or configuration property ever carries a pin; the
 * production {@code ManagedCheckinChrome} bean keeps its intentionally empty pin list. The fixture
 * bean is marked {@code @Primary} only inside this child JVM, and a wrong pin fails the existing
 * {@code validateFixturePins} contract rather than being coerced into trust.
 */
public final class CapacityBootstrapLauncher {

    private CapacityBootstrapLauncher() {}

    public static void main(String[] args) {
        if (args.length < 2) {
            throw new IllegalArgumentException("Capacity bootstrap needs the fixture pin and application arguments");
        }
        String fixturePin = args[0];
        String[] applicationArguments = new String[args.length - 1];
        System.arraycopy(args, 1, applicationArguments, 0, applicationArguments.length);
        new SpringApplicationBuilder(AstralApplication.class)
                .initializers(context -> ((GenericApplicationContext) context)
                        .registerBean(
                                CapacityFixtureChromeWiring.class, () -> new CapacityFixtureChromeWiring(fixturePin)))
                .run(applicationArguments);
    }

    /**
     * Registers the fixture-only {@code @Primary} chrome bean for this child JVM. The production
     * component-scanned bean stays registered; injections in this JVM prefer the fixture bean.
     */
    @Configuration(proxyBeanMethods = false)
    static final class CapacityFixtureChromeWiring {

        private final String fixturePin;

        CapacityFixtureChromeWiring(String fixturePin) {
            this.fixturePin = fixturePin;
        }

        @Bean
        @Primary
        ManagedCheckinChrome fixtureCheckinChrome(
                @Value("${astral.checkin.browser.executable:C:/Program Files/Google/Chrome/Application/chrome.exe}")
                        String executable,
                @Value("${astral.checkin.browser.profile-root:./data/checkin/browser}") String profiles) {
            return new ManagedCheckinChrome(executable, profiles, CheckinBrowserGateway::new, List.of(fixturePin));
        }
    }
}
