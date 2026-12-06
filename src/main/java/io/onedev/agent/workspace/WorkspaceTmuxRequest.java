package io.onedev.agent.workspace;

import java.io.Serializable;
import java.util.List;

public record WorkspaceTmuxRequest(String shellId, List<String> args) implements Serializable {
}
