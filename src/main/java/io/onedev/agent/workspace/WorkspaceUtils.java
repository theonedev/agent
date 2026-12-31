package io.onedev.agent.workspace;

import static io.onedev.agent.AgentUtils.newErrorLogger;
import static io.onedev.agent.AgentUtils.newInfoLogger;
import static io.onedev.agent.AgentUtils.newWarningLogger;
import static io.onedev.k8shelper.KubernetesHelper.buildWorkerClient;
import static io.onedev.k8shelper.KubernetesHelper.checkWorkerStatus;
import static io.onedev.k8shelper.WorkspaceHelper.SETUP_SCRIPT_NAME;
import static io.onedev.k8shelper.WorkspaceHelper.TEARDOWN_SCRIPT_NAME;
import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.onedev.agent.Agent;
import io.onedev.agent.AgentUtils;
import io.onedev.commons.utils.ExplicitException;
import io.onedev.commons.utils.TaskLogger;
import io.onedev.commons.utils.command.Commandline;
import io.onedev.commons.utils.command.ExecutionResult;
import io.onedev.commons.utils.command.LineConsumer;
import io.onedev.k8shelper.CacheProvisioner;
import io.onedev.k8shelper.ScriptConfig;
import io.onedev.k8shelper.UserDataProvisioner;
import io.onedev.k8shelper.WorkspaceHelper;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.Invocation;
import jakarta.ws.rs.client.WebTarget;
import jakarta.ws.rs.core.Response;
import nl.altindag.ssl.SSLFactory;

public class WorkspaceUtils {

	public static final String TASK_PANE_OPTION = "@onedev-task-pane";

	private static final Logger logger = LoggerFactory.getLogger(WorkspaceUtils.class);

	public static GitExecutionResult executeGit(
			@Nullable String dockerSock, String containerName, String[] gitArgs) {
		return executeGit(Agent.dockerPath, dockerSock, containerName, "/onedev-workspace/work", gitArgs);
	}

	public static GitExecutionResult executeGit(File workDir, String[] gitArgs) {
		var git = new Commandline(Agent.gitPath);
		git.workingDir(workDir);
		git.args(gitArgs);

		var stdoutStream = new ByteArrayOutputStream();
		var stderrStream = new ByteArrayOutputStream();
		var returnCode = git.execute(stdoutStream, stderrStream).getReturnCode();
		return new GitExecutionResult(stdoutStream.toByteArray(), stderrStream.toByteArray(), returnCode);
	}

	public static GitExecutionResult executeGit(@Nullable String dockerExecutable,
			@Nullable String dockerSock, String containerName, String containerWorkDirPath,
			String[] gitArgs) {
		var docker = AgentUtils.newDocker(dockerExecutable, dockerSock);
		docker.addArgs("exec", "-w", containerWorkDirPath, containerName, "git");
		docker.addArgs(gitArgs);

		var stdoutStream = new ByteArrayOutputStream();
		var stderrStream = new ByteArrayOutputStream();
		var returnCode = docker.execute(stdoutStream, stderrStream).getReturnCode();
		return new GitExecutionResult(stdoutStream.toByteArray(), stderrStream.toByteArray(), returnCode);
	}

	@Nullable
	public static String getTailscaleIp(Commandline docker, String containerName,
			ScriptConfig scriptConfig, Collection<Integer> containerPorts) {
		var setupCommands = scriptConfig.getSetupCommands();
		if (containerPorts.isEmpty() || setupCommands == null || !setupCommands.contains("tailscale"))
			return null;

		docker.addArgs("exec", containerName, "tailscale", "ip");
		var stdout = new ByteArrayOutputStream();
		var stderr = new ByteArrayOutputStream();
		if (docker.execute(stdout, stderr).getReturnCode() == 0) {
			return stdout.toString(UTF_8).lines()
					.map(String::trim)
					.filter(it -> !it.isEmpty())
					.findFirst()
					.orElse(null);
		} else {
			return null;
		}
	}

	@Nullable
	public static FileData readFileData(File workspaceDir, String path) {
		try {
			return FileData.from(new File(new File(workspaceDir, "work"), path));
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	@Nullable
	public static FileData readFileData(Commandline docker, String containerName, String containerWorkDirPath, String path) {
		// Read inside the container so workspace symlinks cannot expose host files, even if
		// replaced during the read. Pass the path directly to cat to avoid shell interpretation.
		docker.addArgs("exec", containerName, "cat", "--", containerWorkDirPath + "/" + path);
		var stdout = new ByteArrayOutputStream();
		var stderr = new ByteArrayOutputStream();
		if (docker.execute(stdout, stderr).getReturnCode() != 0)
			return null;
		return new FileData(path, stdout.toByteArray(), stdout.size());
	}

	public static void setCommonDockerRunOptions(Commandline docker, String containerName, String runAs,
			boolean alwaysPullImage, @Nullable String cpuLimit, @Nullable String memoryLimit) {
		docker.args("run", "--rm", "--stop-timeout=30", "--name=" + containerName);
		if (alwaysPullImage)
			docker.addArgs("--pull=always");
		docker.addArgs("--user", runAs);
		if (cpuLimit != null)
			docker.addArgs("--cpus", cpuLimit);
		if (memoryLimit != null)
			docker.addArgs("--memory", memoryLimit);
	}

	public static void awaitContainerReady(Future<?> containerFuture, File successfulFile) {
		while (true) {
			if (containerFuture.isDone()) {
				try {
					containerFuture.get();
					throw new ExplicitException("Docker container stopped unexpectedly");
				} catch (InterruptedException | ExecutionException e) {
					throw new RuntimeException(e);
				}
			} else if (successfulFile.exists()) {
				break;
			}
			try {
				Thread.sleep(1000);
			} catch (InterruptedException e) {
				throw new RuntimeException(e);
			}
		}
	}

	public static boolean isWorkspaceActive(String serverUrl, String token, @Nullable SSLFactory sslFactory) {
		Client client = buildWorkerClient(sslFactory);
		try {
			WebTarget target = client.target(serverUrl)
					.path("~api/worker/workspace-active")
					.queryParam("token", token);
			Invocation.Builder builder = target.request();
			try (Response response = builder.get()) {
				checkWorkerStatus("GET", target, response, token);
				return switch (response.readEntity(String.class).strip()) {
					case "true" -> true;
					case "false" -> false;
					default -> throw new ExplicitException("Invalid workspace status response");
				};
			}
		} finally {
			client.close();
		}
	}

	public static void deleteContainerIfExist(Commandline docker, String containerName, TaskLogger logger) {
		docker.args("rm", "-f", containerName);
		var stderr = new ByteArrayOutputStream();
		var result = docker.execute(newInfoLogger(logger), stderr);
		var error = stderr.toString(UTF_8).trim();
		if (!error.equals("Error response from daemon: No such container: " + containerName)) {
			if (!error.isEmpty())
				logger.warning(error);
			result.checkReturnCode();
		}
	}

	public static Map<Integer, Integer> getPublishedPorts(Commandline docker, String containerName, Collection<Integer> containerPorts) {
		docker.args("port", containerName);

		var stdout = new ByteArrayOutputStream();
		var stderr = new ByteArrayOutputStream();
		var result = docker.execute(stdout, stderr);
		if (result.getReturnCode() != 0)
			throw new ExplicitException(new String(stderr.toByteArray(), UTF_8).trim());

		var output = new String(stdout.toByteArray(), UTF_8).trim();
		var portMappings = new HashMap<Integer, Integer>();
		for (var line : output.split("\\R")) {
			var fields = line.split("\\s+->\\s+", 2);
			if (fields.length == 2) {
				var slashIndex = fields[0].indexOf('/');
				var colonIndex = fields[1].lastIndexOf(':');
				try {
					if (slashIndex != -1 && colonIndex != -1
							&& fields[0].substring(slashIndex + 1).equals("tcp")) {
						var containerPort = Integer.parseInt(fields[0].substring(0, slashIndex));
						if (containerPorts.contains(containerPort)
								&& !portMappings.containsKey(containerPort))
							portMappings.put(containerPort,
									Integer.parseInt(fields[1].substring(colonIndex + 1)));
					}
				} catch (NumberFormatException ignored) {
				}
			}
		}
		for (int containerPort : containerPorts) {
			if (!portMappings.containsKey(containerPort))
				throw new ExplicitException(
						"Unable to determine host port mapped to container port " + containerPort);
		}
		return portMappings;
	}

	public static void setupShellProvisioned(ScriptConfig scriptConfig, File workspaceDir, 
			Map<String, String> envVars, TaskLogger logger) {
		WorkspaceHelper.writeScripts(workspaceDir, scriptConfig);
		if (scriptConfig.getSetupCommands() != null) {
			logger.log("Running setup commands...");
			runShellProvisioned(scriptConfig, SETUP_SCRIPT_NAME, workspaceDir, envVars, logger)
					.checkReturnCode();
		}
	}

	/**
	 * Run teardown commands of a shell provisioned workspace. Any error is logged instead of
	 * being propagated, as workspace is being torn down anyway and remaining work (uploading
	 * caches and user data for instance) should still be carried out
	 */
	public static void teardownShellProvisioned(ScriptConfig scriptConfig, File workspaceDir,
			Map<String, String> envVars, TaskLogger logger) {
		if (scriptConfig.getTeardownCommands() != null) {
			logger.log("Running teardown commands...");
			try {
				runShellProvisioned(scriptConfig, TEARDOWN_SCRIPT_NAME, workspaceDir, envVars, logger)
						.checkReturnCode();
			} catch (Throwable t) {
				logger.error("Error running teardown commands", t);
			}
		}
	}

	private static ExecutionResult runShellProvisioned(ScriptConfig scriptConfig, String scriptName,
			File workspaceDir, Map<String, String> envVars, TaskLogger logger) {
		var cmdline = new Commandline(scriptConfig.getScriptExecutable());
		cmdline.addArgs(scriptConfig.getScriptOptions());
		cmdline.workingDir(new File(workspaceDir, "work")).envs(envVars);
		cmdline.addArgs(WorkspaceHelper.getScriptPath(workspaceDir.getAbsolutePath(), scriptName, scriptConfig));
		return cmdline.execute(newInfoLogger(logger), newErrorLogger(logger));
	}

	public static void setupRepository(File workspaceDir, GitSettings gitSettings,
			String runtimeWorkspaceDirPath, TaskLogger logger) {
		var cloneInfo = gitSettings.getCloneInfo();
		var cloneUrl = cloneInfo.getCloneUrl();

		WorkspaceHelper.setupRepository(workspaceDir, new Commandline(Agent.gitPath),
				gitSettings.getUserName(), gitSettings.getUserEmail(), cloneInfo, 
				gitSettings.getCommitHash(), gitSettings.getBranch(), gitSettings.isRetrieveLfs(),
				gitSettings.isRetrieveSubmodules(), Agent.getTrustCertsDir(),
				runtimeWorkspaceDirPath, cloneUrl,
				newInfoLogger(logger), newWarningLogger(logger));
	}

	public static void upload(File workspaceDir, UserDataProvisioner userDataProvisioner, 
				List<CacheProvisioner> cacheProvisioners, TaskLogger logger) {
		userDataProvisioner.upload(workspaceDir, logger);		
		for (var cacheProvisioner : cacheProvisioners) 
			cacheProvisioner.upload(workspaceDir, logger);
	}

	public static List<String> buildTmuxSessionArgs(String shellId, String shellExecutable,
													List<String> shellArgs, Map<String, String> envVars) {
		// Each OneDev terminal has a dedicated tmux server and socket.
		var args = new ArrayList<>(List.of("-L", "onedev-" + shellId,
				"set-option", "-s", "escape-time", "25", ";",
				"set-option", "-g", "history-limit", "10000", ";"));
		if (!shellArgs.isEmpty()) {
			// Configure retention before even a short-lived task can exit. The default
			// exit banner moves the cursor to the bottom, scrolling errors out on resize.
			args.addAll(List.of("set-option", "-g", "remain-on-exit", "on", ";",
					"set-option", "-g", "remain-on-exit-format", "", ";",
					"set-option", "-ag", "window-status-current-format",
					"#{?pane_dead, [#{?pane_dead_signal,signal #{pane_dead_signal},exit #{pane_dead_status}}],}", ";",
					"new-session", "-d", "-n", "Task"));
		} else {
			args.add("new-session");
		}
		for (var envVar : envVars.entrySet())
			args.addAll(List.of("-e", envVar.getKey() + "=" + envVar.getValue()));
		args.add(shellExecutable);
		args.addAll(shellArgs);
		if (!shellArgs.isEmpty()) {
			// Save the pane ID before attaching, where the user can change the active pane.
			args.addAll(List.of(";", "set-option", "-gF", TASK_PANE_OPTION, "#{pane_id}", ";", "attach-session"));
		}
		return args;
	}

	/** Use the configured PATH for both the terminal and its control command. */
	public static Commandline newHostTmux(@Nullable String executable, Map<String, String> workspaceEnv) {
		var tmux = new Commandline(Objects.requireNonNullElse(executable, "tmux"));
		if (workspaceEnv.containsKey("PATH"))
			tmux.envs().put("PATH", workspaceEnv.get("PATH"));
		return tmux;
	}

	public static void killTmuxServer(Commandline docker, String containerName, String tmuxSocket) {
		docker.args("exec", containerName, "tmux", "-L", tmuxSocket, "kill-server");
		docker.execute(new LineConsumer() {
			
			@Override
			public void consume(String line) {
				logger.info(line);
			}

		}, new LineConsumer() {

			@Override
			public void consume(String line) {
				logger.warn(line);
			}

		});
	}

}
