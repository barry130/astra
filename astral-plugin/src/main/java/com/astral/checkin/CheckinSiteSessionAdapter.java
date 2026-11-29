package com.astral.checkin;

import com.astral.checkin.CheckinPersistence.CheckinAccount;
import com.astral.checkin.CheckinPersistence.CheckinProvider;
import com.astral.checkin.CheckinPersistence.CheckinSite;
import com.astral.checkin.proxy.ProxyRoute;
import java.time.Duration;

/** Verifies a Provider grant against a configured target-site identity endpoint. */
public interface CheckinSiteSessionAdapter {
    String type();

    boolean supportsProvider(String providerAdapterType);

    String verifySubject(
            CheckinSite site,
            CheckinAccount account,
            CheckinProvider provider,
            String accessToken,
            ProxyRoute route,
            Runnable beforeNetwork,
            Duration timeout);
}
