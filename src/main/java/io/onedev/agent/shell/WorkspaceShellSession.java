package io.onedev.agent.shell;

import static io.onedev.agent.MessageTypes.WORKSPACE_SHELL_EXIT;

import java.util.List;
import java.util.function.Supplier;

import org.eclipse.jetty.websocket.api.Session;
import org.jspecify.annotations.Nullable;

import io.onedev.agent.AgentSocket;
import io.onedev.commons.utils.command.Commandline;

public class WorkspaceShellSession extends ShellSession {

	private final String workspaceToken;

	private final String serverUrl;
	
	private final Supplier<Commandline> tmux;

	public WorkspaceShellSession(String workspaceToken, String serverUrl, String sessionId, Session agentSession,
			Commandline cmdline, Supplier<Commandline> tmux, @Nullable Runnable onTerminate) {
		super(sessionId, agentSession, WORKSPACE_SHELL_EXIT, cmdline, onTerminate);
		this.workspaceToken = workspaceToken;
		this.serverUrl = serverUrl;
		this.tmux = tmux;
	}

	public String executeTmux(List<String> args) {
		return tmux.get().addArgs("-L", "onedev-" + sessionId).addArgs(args).executeAndGetOutput();
	}
	
	@Override
	protected void onOutput(String base64Data) {
		AgentSocket.sendOutput(agentSession, new WorkspaceShellOutputRequest(sessionId, base64Data));
	}	

	public String getServerUrl() {
		return serverUrl;
	}

	public String getWorkspaceToken() {
		return workspaceToken;
	}

}
