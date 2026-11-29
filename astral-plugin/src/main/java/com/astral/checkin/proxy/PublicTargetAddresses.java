package com.astral.checkin.proxy;

import com.astral.storage.http.PinnedDnsResolver;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

public final class PublicTargetAddresses {
    private PublicTargetAddresses() {}

    public static boolean isPublic(InetAddress address) {
        if (!(address instanceof Inet6Address ipv6)) {
            return PinnedDnsResolver.isPublicIpv4(address);
        }
        if (ipv6.getScopeId() != 0) return false;
        byte[] bytes = address.getAddress();
        int first = bytes[0] & 255;
        int second = bytes[1] & 255;
        int third = bytes[2] & 255;
        int fourth = bytes[3] & 255;
        if ((first & 224) != 32) return false;
        if (first == 32 && second == 1) {
            if (third < 2 || third == 13 && fourth == 184) return false;
        }
        if (first == 32 && second == 2) return false;
        return first != 63 || second != 255 || (third & 240) != 0;
    }

    public static List<InetAddress> validate(InetAddress[] addresses) throws UnknownHostException {
        if (addresses == null || addresses.length == 0) throw new UnknownHostException("DNS_LOOKUP_FAILED");
        var unique = new LinkedHashSet<InetAddress>();
        for (InetAddress address : addresses) {
            if (!isPublic(address)) throw new UnknownHostException("DNS_ADDRESS_REJECTED");
            unique.add(address);
        }
        var ipv4 = new ArrayDeque<InetAddress>();
        var ipv6 = new ArrayDeque<InetAddress>();
        for (InetAddress address : unique) {
            (address instanceof Inet6Address ? ipv6 : ipv4).add(address);
        }
        var result = new ArrayList<InetAddress>();
        boolean preferIpv6 = addresses[0] instanceof Inet6Address;
        while (!ipv4.isEmpty() || !ipv6.isEmpty()) {
            var preferred = preferIpv6 ? ipv6 : ipv4;
            var alternate = preferIpv6 ? ipv4 : ipv6;
            result.add((preferred.isEmpty() ? alternate : preferred).removeFirst());
            preferIpv6 = !preferIpv6;
        }
        return List.copyOf(result);
    }
}
