package dev.codexlan.remote;

final class ConnectionModeSelection {
    static final String LAN = "lan";
    static final String EASYTIER = "easytier";
    static final String NATPIERCE = "natpierce";

    private ConnectionModeSelection() {}

    static String savedMode(String mode) {
        if (EASYTIER.equals(mode) || NATPIERCE.equals(mode)) return mode;
        return LAN;
    }

    static String selectedMode(int selectedId, int lanId, int easyTierId, int natPierceId) {
        if (selectedId == easyTierId) return EASYTIER;
        if (selectedId == natPierceId) return NATPIERCE;
        return LAN;
    }

    static boolean needsAddress(String mode) {
        return !NATPIERCE.equals(mode);
    }

    static boolean usesEasyTierSettings(String mode) {
        return EASYTIER.equals(mode);
    }

    static boolean usesNatPierceSettings(String mode) {
        return NATPIERCE.equals(mode);
    }
}
