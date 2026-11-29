package com.astral.checkin.proxy;

import com.fasterxml.jackson.annotation.JsonIgnore;

/** Internal egress capability, never an administration response. */
public record ProxyRoute(
        Long leaseId,
        Long nodeId,
        @JsonIgnore String scheme,
        @JsonIgnore String host,
        @JsonIgnore int port,
        @JsonIgnore String username,
        @JsonIgnore String password,
        @JsonIgnore String protocolConfig) {
    private static final ProxyRoute DIRECT = new ProxyRoute(null, null, null, null, 0, null, null, null);

    public ProxyRoute(
            Long leaseId, Long nodeId, String scheme, String host, int port, String username, String password) {
        this(leaseId, nodeId, scheme, host, port, username, password, null);
    }

    public static ProxyRoute direct() {
        return DIRECT;
    }

    public boolean isDirect() {
        return this == DIRECT;
    }

    @Override
    public String toString() {
        return "ProxyRoute[leaseId=" + leaseId + ",nodeId=" + nodeId + "]";
    }
}
