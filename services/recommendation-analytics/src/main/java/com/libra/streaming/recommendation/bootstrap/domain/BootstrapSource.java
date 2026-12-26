package com.libra.streaming.recommendation.bootstrap.domain;

/**
 * What a bootstrap reads from Core, in the order it reads them. Profiles come first so that tombstones exist before
 * replayed playback facts and engagement changes arrive (the facts would be unlinked and the changes ignored either
 * way; this keeps the run's work minimal). ENGAGEMENT (RA06.1) replays {@code core.engagement.v1}.
 */
public enum BootstrapSource { PROFILES, CATALOG, PLAYBACK, ENGAGEMENT }
