package de.voicecrack.voiceNationCore.models;

public record Report(int id, String reporterName, String targetName, String type, String reason,
                     String evidence, String status, long createdAt) {}
