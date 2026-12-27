package dev.codexlan.remote;

import java.net.URI;

/** Foreground route selection. All times are elapsed realtime, never wall-clock time. */
final class SmartRoutePolicy {
    enum Link { BLOCKED, HEALTHY, TRANSPORT_LOST, PROBE_ONLY }
    enum Target { NONE, LAN, EASYTIER }

    static final long LAN_STABLE_MS = 4000;
    static final long LOSS_STABLE_MS = 2000;
    static final long HOLD_MS = 30000;

    static boolean supported(String mode) {
        return "lan".equals(mode) || "easytier".equals(mode);
    }

    static boolean canSwitch(String current, String saved, String next) {
        return supported(current) && current.equals(saved) && supported(next) && !current.equals(next);
    }

    static boolean distinctHosts(String original, String candidate, String natPierce) {
        if (original == null || candidate == null) return false;
        try {
            String from = URI.create(original).getHost();
            String to = URI.create(candidate).getHost();
            if (from == null || to == null || from.equalsIgnoreCase(to)) return false;
            if (natPierce == null || natPierce.isEmpty()) return true;
            String excluded = URI.create(natPierce.contains("://") ? natPierce : "https://" + natPierce).getHost();
            return excluded != null && !from.equalsIgnoreCase(excluded) && !to.equalsIgnoreCase(excluded);
        } catch (IllegalArgumentException invalid) { return false; }
    }

    record Session(boolean enabled, boolean visible, boolean paused, boolean sending,
                   boolean pairing, boolean transferring) {
        Target target(String mode, Link link) {
            return target(mode, link, false);
        }
        Target target(String mode, Link link, boolean startedVpn) {
            if (!enabled || !visible || paused || sending || pairing || transferring) return Target.NONE;
            if ("lan".equals(mode) && (link == Link.TRANSPORT_LOST || startedVpn && link == Link.PROBE_ONLY)) return Target.EASYTIER;
            if ("easytier".equals(mode) && (link == Link.HEALTHY || link == Link.TRANSPORT_LOST)) return Target.LAN;
            return Target.NONE;
        }
    }

    static boolean networkAllowed(Target target, boolean online, boolean local, boolean natPierce,
                                  boolean otherVpn, boolean authorized) {
        if (!online || natPierce || otherVpn || !authorized) return false;
        return target == Target.EASYTIER || target == Target.LAN && local;
    }

    private Target pending = Target.NONE;
    private long network, since, holdUntil, failedNetwork, retryAt;
    private int failures;

    // Never combine observations from two different physical networks or directions.
    boolean ready(Target target, long physicalNetwork, long now) {
        if (target == Target.NONE || physicalNetwork == 0 || now < holdUntil
                || physicalNetwork == failedNetwork && now < retryAt) {
            reset();
            return false;
        }
        if (target != pending || physicalNetwork != network || now < since) {
            pending = target;
            network = physicalNetwork;
            since = now;
            return false;
        }
        return now - since >= (target == Target.LAN ? LAN_STABLE_MS : LOSS_STABLE_MS);
    }

    void reset() {
        pending = Target.NONE;
    }

    void failed(long physicalNetwork, long now) {
        reset();
        if (physicalNetwork != failedNetwork) failures = 0;
        failedNetwork = physicalNetwork;
        retryAt = now + (HOLD_MS << Math.min(failures, 2));
        failures = Math.min(2, failures + 1);
    }

    void switched(long now) {
        reset();
        holdUntil = now + HOLD_MS;
        failedNetwork = 0;
        retryAt = 0;
        failures = 0;
    }
}
