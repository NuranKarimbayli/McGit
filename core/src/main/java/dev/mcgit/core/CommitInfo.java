package dev.mcgit.core;

/**
 * A single commit for {@code /mcgit log} display.
 *
 * @param id            full 40-char commit hash
 * @param message       commit message (first line subject + body as stored)
 * @param epochSeconds  committer timestamp
 */
public record CommitInfo(String id, String message, long epochSeconds) {

    public String shortId() {
        return id.length() > 7 ? id.substring(0, 7) : id;
    }
}
