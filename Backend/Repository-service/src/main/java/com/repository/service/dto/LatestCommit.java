package com.repository.service.dto;

// The JSON we return for GET /api/repos/{owner}/{name}/head.
// It holds only the SHA of the latest commit on the default branch.
public record LatestCommit(
        String commitSha
) {

}
