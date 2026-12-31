package com.xa.mass.shortsse;

/** Deployment capacity only. The live group-channel grant controls new submissions. */
public record VideoLimits(int maxPending, int maxRequestBytes) {
    public static final VideoLimits DEFAULT = new VideoLimits(32, 4 * 1024 * 1024);
    public VideoLimits {
        if (maxPending < 1 || maxPending > 4096 || maxRequestBytes < 1 || maxRequestBytes > 8 * 1024 * 1024)
            throw new IllegalArgumentException("Invalid XA LLM video capacity (1..4096) or input (1..8388608)");
    }
}
