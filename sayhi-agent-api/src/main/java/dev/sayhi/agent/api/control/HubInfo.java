package dev.sayhi.agent.api.control;

import java.util.List;
import java.util.Set;

/** Hub 的实际部署信息。不会返回工作区绝对路径和模型凭据。 */
public record HubInfo(String projectId, String environment, String codeSha, String agentSha,
                      String configHash, String piVersion, List<Role> roles, Set<String> allowedModels,
                      int discussionReplyLimit, HubAccess.Mode mode) {
    public record Role(String name, String directory, String model) {}

    public String projectKey() {
        return projectId + "~" + environment;
    }
}
