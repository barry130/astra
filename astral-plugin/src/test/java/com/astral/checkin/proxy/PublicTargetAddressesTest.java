package com.astral.checkin.proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import org.junit.jupiter.api.Test;

class PublicTargetAddressesTest {
    @Test
    void acceptsPublicFamiliesAndAlternatesThemWithoutResolvingAgain() throws Exception {
        var ipv6 = InetAddress.getByName("2606:4700:4700::1111");
        var anotherIpv6 = InetAddress.getByName("2001:4860:4860::8888");
        var ipv4 = InetAddress.getByName("1.1.1.1");
        assertThat(PublicTargetAddresses.validate(new InetAddress[] {ipv6, anotherIpv6, ipv4, ipv6}))
                .containsExactly(ipv6, ipv4, anotherIpv6);
        assertThat(PublicTargetAddresses.validate(new InetAddress[] {ipv4})).containsExactly(ipv4);
        assertThat(PublicTargetAddresses.validate(new InetAddress[] {ipv6})).containsExactly(ipv6);
    }

    @Test
    void rejectsPrivateMappedTransitionDocumentationAndReservedTargets() throws Exception {
        for (String address : List.of(
                "::",
                "::1",
                "fe80::1",
                "fc00::1",
                "ff02::1",
                "::ffff:127.0.0.1",
                "64:ff9b::7f00:1",
                "2002:7f00:1::",
                "2001::1",
                "2001:2::1",
                "2001:db8::1",
                "3fff::1",
                "4000::1",
                "198.18.0.1",
                "127.0.0.1")) {
            var rejected = InetAddress.getByName(address);
            assertThat(PublicTargetAddresses.isPublic(rejected)).as(address).isFalse();
            assertThatThrownBy(() -> PublicTargetAddresses.validate(
                            new InetAddress[] {InetAddress.getByName("1.1.1.1"), rejected}))
                    .isInstanceOf(UnknownHostException.class)
                    .hasMessage("DNS_ADDRESS_REJECTED");
        }
        assertThat(PublicTargetAddresses.isPublic(null)).isFalse();
    }
}
