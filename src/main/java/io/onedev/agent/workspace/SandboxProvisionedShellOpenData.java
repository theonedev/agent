package io.onedev.agent.workspace;

import java.util.List;

public class SandboxProvisionedShellOpenData extends WorkspaceShellOpenData {
	private static final long serialVersionUID = 1L;

	public SandboxProvisionedShellOpenData(String token, String shellId, Long projectId,
			Long workspaceNumber, String shellExecutable, List<String> shellArgs) {
		super(token, shellId, projectId, workspaceNumber, shellExecutable, shellArgs);
	}
}
