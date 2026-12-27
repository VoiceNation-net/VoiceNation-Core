package de.voicecrack.voiceNationCore.api;

@FunctionalInterface
public interface BanEvasionAlertListener {
    void onBanEvasionAlert(BanEvasionAlert alert);
}
