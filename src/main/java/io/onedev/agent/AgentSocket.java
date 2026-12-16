package io.onedev.agent;

import static io.onedev.agent.AgentUtils.callWithRegistryLogins;
import static io.onedev.agent.AgentUtils.changeOwner;
import static io.onedev.agent.AgentUtils.encodeBase64Error;
import static io.onedev.agent.AgentUtils.getHostPath;
import static io.onedev.agent.AgentUtils.getOsIds;
import static io.onedev.agent.AgentUtils.newDocker;
import static io.onedev.agent.AgentUtils.newDockerKiller;
import static io.onedev.agent.RuntimeTestUtils.testHost;
import static io.onedev.agent.RuntimeTestUtils.testServerConnection;
import static io.onedev.agent.job.JobUtils.buildImage;
import static io.onedev.agent.job.JobUtils.createNetwork;
import static io.onedev.agent.job.JobUtils.deleteNetwork;
import static io.onedev.agent.job.JobUtils.getBuildDir;
import static io.onedev.agent.job.JobUtils.getEntrypointArgs;
import static io.onedev.agent.job.JobUtils.pruneBuilderCache;
import static io.onedev.agent.job.JobUtils.runImagetools;
import static io.onedev.agent.job.JobUtils.runStep;
import static io.onedev.agent.job.JobUtils.startService;
import static io.onedev.agent.workspace.WorkspaceUtils.awaitContainerReady;
import static io.onedev.agent.workspace.WorkspaceUtils.getPublishedPorts;
import static io.onedev.agent.workspace.WorkspaceUtils.getTailscaleIp;
import static io.onedev.agent.workspace.WorkspaceUtils.setupRepository;
import static io.onedev.agent.workspace.WorkspaceUtils.setupShellProvisioned;
import static io.onedev.agent.workspace.WorkspaceUtils.teardownShellProvisioned;
import static io.onedev.agent.workspace.WorkspaceUtils.upload;
import static io.onedev.k8shelper.JobHelper.BUILD_PATH;
import static io.onedev.k8shelper.JobHelper.downloadDependencies;
import static io.onedev.k8shelper.JobHelper.runServerStep;
import static io.onedev.k8shelper.JobHelper.stringifyStepPosition;
import static io.onedev.k8shelper.KubernetesHelper.buildWorkerClient;
import static io.onedev.k8shelper.KubernetesHelper.cloneRepository;
import static io.onedev.k8shelper.KubernetesHelper.initRepository;
import static io.onedev.k8shelper.KubernetesHelper.replacePlaceholders;
import static io.onedev.k8shelper.KubernetesHelper.setupGitCerts;
import static io.onedev.k8shelper.RegistryLoginFacade.merge;
import static io.onedev.k8shelper.WorkspaceHelper.CONTAINER_READY_FILE;
import static io.onedev.k8shelper.WorkspaceHelper.WORKSPACE_PATH;
import static io.onedev.k8shelper.WorkspaceHelper.buildEnvVars;
import static java.lang.System.lineSeparator;
import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Serializable;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.regex.Matcher;

import jakarta.ws.rs.client.Invocation;
import jakarta.ws.rs.client.WebTarget;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;

import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang3.SerializationUtils;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.SystemUtils;
import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import org.eclipse.jetty.websocket.api.annotations.OnWebSocketClose;
import org.eclipse.jetty.websocket.api.annotations.OnWebSocketOpen;
import org.eclipse.jetty.websocket.api.annotations.OnWebSocketError;
import org.eclipse.jetty.websocket.api.annotations.OnWebSocketMessage;
import org.eclipse.jetty.websocket.api.annotations.WebSocket;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.base.Splitter;

import io.onedev.agent.job.DockerJobData;
import io.onedev.agent.job.HostJobData;
import io.onedev.agent.job.JobResumeData;
import io.onedev.agent.job.JobUtils;
import io.onedev.agent.job.LogRequest;
import io.onedev.agent.job.SandboxJobController;
import io.onedev.agent.job.SandboxJobData;
import io.onedev.agent.job.TestSandboxJobData;
import io.onedev.agent.job.TestDockerJobData;
import io.onedev.agent.job.TestHostJobData;
import io.onedev.agent.shell.JobShellInputRequest;
import io.onedev.agent.shell.JobShellOpenData;
import io.onedev.agent.shell.JobShellOutputRequest;
import io.onedev.agent.shell.JobShellResizeRequest;
import io.onedev.agent.shell.JobShellSession;
import io.onedev.agent.shell.ShellOutputRequest;
import io.onedev.agent.shell.ShellSession;
import io.onedev.agent.shell.WorkspaceShellInputRequest;
import io.onedev.agent.shell.WorkspaceShellOutputRequest;
import io.onedev.agent.shell.WorkspaceShellResizeRequest;
import io.onedev.agent.shell.WorkspaceShellSession;
import io.onedev.agent.workspace.DockerProvisionedShellOpenData;
import io.onedev.agent.workspace.FileData;
import io.onedev.agent.workspace.GitExecutionResult;
import io.onedev.agent.workspace.ProvisionDockerWorkspaceData;
import io.onedev.agent.workspace.ProvisionSandboxWorkspaceData;
import io.onedev.agent.workspace.ProvisionHostWorkspaceData;
import io.onedev.agent.workspace.SandboxProvisionedShellOpenData;
import io.onedev.agent.workspace.SandboxWorkspaceController;
import io.onedev.agent.workspace.ShellProvisionedShellOpenData;
import io.onedev.agent.workspace.StopWorkspaceRequest;
import io.onedev.agent.workspace.TestDockerWorkspaceData;
import io.onedev.agent.workspace.TestSandboxWorkspaceData;
import io.onedev.agent.workspace.TestHostWorkspaceData;
import io.onedev.agent.workspace.WorkspaceAwaitRequest;
import io.onedev.agent.workspace.WorkspaceDeleteRequest;
import io.onedev.agent.workspace.WorkspaceFileDataRequest;
import io.onedev.agent.workspace.WorkspaceGitCommandRequest;
import io.onedev.agent.workspace.WorkspaceProvisioned;
import io.onedev.agent.workspace.WorkspaceShellOpenData;
import io.onedev.agent.workspace.WorkspaceTmuxRequest;
import io.onedev.agent.workspace.WorkspaceUtils;
import io.onedev.commons.bootstrap.Bootstrap;
import io.onedev.commons.bootstrap.SecretMasker;
import io.onedev.commons.utils.ExceptionUtils;
import io.onedev.commons.utils.ExplicitException;
import io.onedev.commons.utils.FileUtils;
import io.onedev.commons.utils.StringUtils;
import io.onedev.commons.utils.TarUtils;
import io.onedev.commons.utils.TaskLogger;
import io.onedev.commons.utils.command.Commandline;
import io.onedev.k8shelper.BuildImageFacade;
import io.onedev.k8shelper.CacheAvailability;
import io.onedev.k8shelper.CacheConfigFacade;
import io.onedev.k8shelper.CacheProvisioner;
import io.onedev.k8shelper.CheckoutFacade;
import io.onedev.k8shelper.CloneInfo;
import io.onedev.k8shelper.CommandFacade;
import io.onedev.k8shelper.CompositeFacade;
import io.onedev.k8shelper.ConfigFileProvisioner;
import io.onedev.k8shelper.JobHelper;
import io.onedev.k8shelper.KubernetesHelper;
import io.onedev.k8shelper.LeafFacade;
import io.onedev.k8shelper.LeafHandler;
import io.onedev.k8shelper.PruneBuilderCacheFacade;
import io.onedev.k8shelper.RunContainerFacade;
import io.onedev.k8shelper.RunImagetoolsFacade;
import io.onedev.k8shelper.ServerSideFacade;
import io.onedev.k8shelper.SetupCacheFacade;
import io.onedev.k8shelper.UserDataFacade;
import io.onedev.k8shelper.UserDataProvisioner;
import io.onedev.k8shelper.VolumeMountFacade;
import io.onedev.k8shelper.WorkspaceHelper;

@SuppressWarnings({"BusyWait", "LocalVariableUsedAndDeclaredInDifferentSwitchBranches"})
@WebSocket
public class AgentSocket implements Runnable {

	private static final Logger logger = LoggerFactory.getLogger(AgentSocket.class);
	
	static final class RunningJob {

		private final Thread thread;

		private final String serverUrl;

		RunningJob(Thread thread, String serverUrl) {
			this.thread = thread;
			this.serverUrl = serverUrl;
		}
	}

	static class WorkspaceTask<V> extends AwaitableFutureTask<V> {

		private final String serverUrl;

		WorkspaceTask(String serverUrl, Callable<V> callable) {
			super(callable);
			this.serverUrl = serverUrl;
		}
	}

	private static final Map<String, RunningJob> jobThreads = new ConcurrentHashMap<>();

	private static final Map<String, SandboxWorkspaceController> sandboxWorkspaces = new ConcurrentHashMap<>();

	private static final Map<String, SandboxJobController> sandboxJobs = new ConcurrentHashMap<>();

	private static final Map<File, SandboxJobController> sandboxBuilds = new ConcurrentHashMap<>();

	private static final Map<String, JobShellSession> jobShellSessions = new ConcurrentHashMap<>();

	private static final Map<String, LeafFacade> runningSteps = new ConcurrentHashMap<>();
	
	private static final Map<String, String> jobContainerNames = new ConcurrentHashMap<>();
	
	private static final Map<String, WorkspaceTask<?>> workspaceProvisionTasks = new ConcurrentHashMap<>();

	private static final Map<String, WorkspaceTask<?>> workspaceServeTasks = new ConcurrentHashMap<>();

	private static final Set<String> workspaceUploads = ConcurrentHashMap.newKeySet();
	
	private static final Map<String, WorkspaceShellSession> workspaceShellSessions = new ConcurrentHashMap<>();
			
	private Session session;
	
	private volatile Thread thread;
	
	private volatile boolean stopped;

	@OnWebSocketOpen
	public void onConnect(Session session) {
		logger.info("Connected to server");
		this.session = session;
		thread = new Thread(this);
		thread.start();
	}
	
	@OnWebSocketMessage
	public void onMessage(ByteBuffer payload, Callback callback) {
		try {
			byte[] bytes = new byte[payload.remaining()];
			payload.get(bytes);
			Message message = Message.of(bytes, 0, bytes.length);
			byte[] messageData = message.getData();
			try {
				switch (message.getType()) {
				case UPDATE:
					String versionAtServer = new String(messageData, UTF_8);
					File wrapperConfFile = new File(Agent.installDir, "conf/wrapper.conf");
					File logbackConfigFile = new File(Agent.installDir, "conf/logback.xml");
					if (!versionAtServer.equals(Agent.version)) {
						logger.info("Updating agent to version " + versionAtServer + "...");
                        try (var client = buildWorkerClient(Agent.sslFactory)) {
                            WebTarget target = client.target(Agent.serverUrl).path("~downloads/agent-lib");
                            Invocation.Builder builder = target.request();
                            builder.header(HttpHeaders.AUTHORIZATION, KubernetesHelper.BEARER + " " + Agent.token);

                            try (Response response = builder.get()) {
                                KubernetesHelper.checkWorkerStatus("GET", target, response, Agent.token);

                                File newLibDir = new File(Agent.installDir, "lib/" + versionAtServer);
                                FileUtils.cleanDir(newLibDir);
                                try (InputStream is = response.readEntity(InputStream.class)) {
                                    TarUtils.untar(is, newLibDir, false);
                                }

                                String wrapperConf = FileUtils.readFileToString(wrapperConfFile, UTF_8);
                                wrapperConf = wrapperConf.replace("../lib/" + Agent.version + "/", "../lib/" + versionAtServer + "/");
                                wrapperConf = wrapperConf.replace("-XX:+IgnoreUnrecognizedVMOptions", "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED");

                                if (!wrapperConf.contains("java.base/jdk.internal.ref=ALL-UNNAMED")) {
                                    wrapperConf += ""
                                            + "\r\nwrapper.java.additional.30=--add-modules=java.se"
                                            + "\r\nwrapper.java.additional.31=--add-exports=java.base/jdk.internal.ref=ALL-UNNAMED"
                                            + "\r\nwrapper.java.additional.32=--add-opens=java.management/sun.management=ALL-UNNAMED"
                                            + "\r\nwrapper.java.additional.33=--add-opens=jdk.management/com.sun.management.internal=ALL-UNNAMED";
                                }
                                if (!wrapperConf.contains("java.base/sun.nio.fs=ALL-UNNAMED")) {
                                    wrapperConf += "\r\nwrapper.java.additional.50=--add-opens=java.base/sun.nio.fs=ALL-UNNAMED";
                                }
                                if (!wrapperConf.contains("wrapper.disable_console_input"))
                                    wrapperConf += "\r\nwrapper.disable_console_input=TRUE";

                                wrapperConf = wrapperConf.replaceAll("\r\n(\r\n)+\r\n", "\r\n\r\n");
                                wrapperConf = wrapperConf.replaceAll("\n(\n)+\n", "\n\n");
                                wrapperConf = wrapperConf.replace(
                                        "wrapperConfwrapper.java.additional.30=--add-modules=java.se",
                                        "wrapper.java.additional.30=--add-modules=java.se");

                                FileUtils.writeStringToFile(wrapperConfFile, wrapperConf, UTF_8);

                                String logbackConfig = FileUtils.readFileToString(logbackConfigFile, UTF_8);
                                if (!logbackConfig.contains("MaskingPatternLayout")) {
                                    logbackConfig = Strings.CS.replace(logbackConfig,
                                            "ch.qos.logback.classic.encoder.PatternLayoutEncoder",
                                            "ch.qos.logback.core.encoder.LayoutWrappingEncoder");
                                    logbackConfig = Strings.CS.replace(logbackConfig,
                                            "<pattern>",
                                            "<layout class=\"io.onedev.commons.bootstrap.MaskingPatternLayout\">\n				<pattern>");
                                    logbackConfig = Strings.CS.replace(logbackConfig,
                                            "</pattern>",
                                            "</pattern>\n			</layout>");
                                }
                                if (!logbackConfig.contains("<charset>UTF-8</charset>")) {
                                    logbackConfig = logbackConfig.replaceFirst(
                                            "<file>\\$\\{logback\\.logFile\\}</file>\\s*<encoder class=\"ch\\.qos\\.logback\\.core\\.encoder\\.LayoutWrappingEncoder\">",
                                            Matcher.quoteReplacement("<file>${logback.logFile}</file>\n\t\t<encoder class=\"ch.qos.logback.core.encoder.LayoutWrappingEncoder\">\n\t\t\t<charset>UTF-8</charset>"));
                                }
                                FileUtils.writeStringToFile(logbackConfigFile, logbackConfig, UTF_8);
                            }
                        }
						Agent.restart();
					} else {
						if (!Agent.isSandboxMode()) {
							var wrapperConfChanged = false;
							String wrapperConf = FileUtils.readFileToString(wrapperConfFile, UTF_8);
							var lines = Splitter.on('\n').trimResults().splitToList(wrapperConf);
							if (lines.stream().noneMatch(it -> it.contains("-XX:MaxRAMPercentage"))) {
								wrapperConfChanged = true;
								lines = new ArrayList<>(lines);
								lines.removeIf(line -> line.contains("Maximum Java Heap Size (in MB)") || line.contains("wrapper.java.maxmemory"));

								int appendIndex = lines.size();
								for (int i = 0; i < lines.size(); i++) {
									if (lines.get(i).contains("wrapper.java.additional.50")) {
										appendIndex = i + 1;
										break;
									}
								}
								lines.add(appendIndex, "set.default.max_memory_percent=50");
								lines.add(appendIndex, "");
								lines.add(appendIndex, "wrapper.java.additional.100=-XX:MaxRAMPercentage=%max_memory_percent%");
								wrapperConf = StringUtils.join(lineSeparator(), lines);
							}
							if (!wrapperConf.contains("-Djdk.io.File.allowDeleteReadOnlyFiles=true")) {
								wrapperConfChanged = true;
								wrapperConf += lineSeparator() + "wrapper.java.additional.150=-Djdk.io.File.allowDeleteReadOnlyFiles=true" + lineSeparator();
							}
							if (wrapperConf.contains("wrapper.java.version.min=11")) {
								wrapperConfChanged = true;
								wrapperConf = wrapperConf.replace( "wrapper.java.version.min=11", "wrapper.java.version.min=17");
								wrapperConf = wrapperConf.replace("Java version 11", "Java version 17");
								wrapperConf = wrapperConf.replace("Java 11 or higher", "Java 17 or higher");
							}

							if (wrapperConfChanged)
								FileUtils.writeStringToFile(wrapperConfFile, wrapperConf, UTF_8);

							var logbackConfigChanged = false;
							String logbackConfig = FileUtils.readFileToString(logbackConfigFile, UTF_8);
							if (!logbackConfig.contains("<charset>UTF-8</charset>")) {
								logbackConfigChanged = true;
								logbackConfig = logbackConfig.replaceFirst(
										"<file>\\$\\{logback\\.logFile\\}</file>\\s*<encoder class=\"ch\\.qos\\.logback\\.core\\.encoder\\.LayoutWrappingEncoder\">",
										Matcher.quoteReplacement("<file>${logback.logFile}</file>\n\t\t<encoder class=\"ch.qos.logback.core.encoder.LayoutWrappingEncoder\">\n\t\t\t<charset>UTF-8</charset>"));
							}
							if (logbackConfigChanged)
								FileUtils.writeStringToFile(logbackConfigFile, logbackConfig, UTF_8);

							if (wrapperConfChanged || logbackConfigChanged) {
								Agent.restart();
								break;
							}
						}

						AgentData agentData = new AgentData(Agent.token, Agent.osInfo,
								Agent.name, Agent.ipAddress, Agent.cpuCount, Agent.attributes);
						new Message(MessageTypes.AGENT_DATA, agentData).sendBy(session);
					}
					break;
				case UPDATE_ATTRIBUTES:
					Map<String, String> attributes = SerializationUtils.deserialize(messageData);
					Agent.attributes = attributes;
					Properties props = new Properties();
					props.putAll(attributes);
					try (var os = new BufferedOutputStream(new FileOutputStream(new File(Agent.installDir, "conf/attributes.properties")))) {
						props.store(os, null);
					}
					break;
				case RESTART:
					logger.info("Request to restart by server");
					Agent.restart();
					break;
				case STOP:
					logger.info("Request to stop by server");
					Agent.stop();
					break;
				case ERROR:
					throw new RuntimeException(new String(messageData, UTF_8));
				case REQUEST:
					Bootstrap.executorService.execute(() -> {
						try {
							CallData request = SerializationUtils.deserialize(messageData);
							CallData response = new CallData(request.getUuid(), service(request.getPayload()));
							new Message(MessageTypes.RESPONSE, response).sendBy(session);
						} catch (Exception e) {
							logger.error("Error handling websocket request", e);
						}
					});
					break;
				case RESPONSE:
					WebsocketUtils.onResponse(SerializationUtils.deserialize(messageData));
					break;
				case CANCEL_JOB:
					String jobToken = new String(messageData, UTF_8);
					cancelJob(jobToken);
					break;
				case RESUME_JOB:
					JobResumeData jobResumeData = SerializationUtils.deserialize(messageData);
					resumeJob(jobResumeData);
					break;
				case JOB_SHELL_OPEN:
					JobShellOpenData jobShellOpenData = SerializationUtils.deserialize(messageData);
					String sessionId = jobShellOpenData.getSessionId();
					jobToken = jobShellOpenData.getJobToken();
					var runningJob = jobThreads.get(jobToken);
					if (runningJob == null) {
						sendOutput(session, new JobShellOutputRequest(sessionId, encodeBase64Error("Job not running")));
						break;
					}

					switch (jobShellOpenData.getMode()) {
					case SANDBOX -> {
						var sandbox = sandboxJobs.get(jobToken);
						if (sandbox != null) {
							jobShellSessions.put(sessionId, new JobShellSession(jobToken, runningJob.serverUrl, sessionId, session,
									sandbox.openShell()));
						} else {
							sendOutput(session, new JobShellOutputRequest(sessionId, encodeBase64Error("Sandbox not running")));
						}
					}
					case CONTAINER -> {
						String containerName = jobContainerNames.get(jobToken);
						if (containerName != null) {
							Commandline docker = newDocker(jobShellOpenData.getDockerSock());
							docker.addArgs("exec", "-it", containerName);
							LeafFacade runningStep = runningSteps.get(jobToken);
							if (runningStep instanceof CommandFacade commandStep) {
                                docker.addArgs(commandStep.getExecutable());
							} else {
								docker.addArgs("sh");
							}
							jobShellSessions.put(sessionId, new JobShellSession(jobToken, runningJob.serverUrl, sessionId, session, docker));
						} else {
							sendOutput(session, new JobShellOutputRequest(sessionId, encodeBase64Error("Container not running")));
						}
					}
					case HOST -> {
						File buildDir = getBuildDir(Agent.getTempDir(), jobShellOpenData.getProjectId(),
								jobShellOpenData.getBuildNumber(), jobShellOpenData.getSubmitSequence());
						if (buildDir.exists()) {
							Commandline shell;
							LeafFacade runningStep = runningSteps.get(jobToken);
							if (runningStep instanceof CommandFacade commandStep) {
                                shell = new Commandline(commandStep.getExecutable());
							} else if (SystemUtils.IS_OS_WINDOWS) {
								shell = new Commandline("cmd");
							} else {
								shell = new Commandline("sh");
							}
							shell.workingDir(new File(buildDir, "work"));
							jobShellSessions.put(sessionId, new JobShellSession(jobToken, runningJob.serverUrl, sessionId, session, shell));
						} else {
							sendOutput(session, new JobShellOutputRequest(sessionId, encodeBase64Error("Job not running")));
						}
					}
					}
					break;
				case JOB_SHELL_TERMINATE:
					sessionId = new String(messageData, UTF_8);
					ShellSession shellSession = jobShellSessions.remove(sessionId);
					if (shellSession != null)
						shellSession.exit();
					break;
				case JOB_SHELL_INPUT:
					JobShellInputRequest jobShellInputRequest = SerializationUtils.deserialize(messageData);
					shellSession = jobShellSessions.get(jobShellInputRequest.getSessionId());
					if (shellSession != null)
						shellSession.writeToStdin(jobShellInputRequest.getData());
					break;
				case JOB_SHELL_RESIZE:
					JobShellResizeRequest jobShellResizeRequest = SerializationUtils.deserialize(messageData);
					shellSession = jobShellSessions.get(jobShellResizeRequest.getSessionId());
					if (shellSession != null)
						shellSession.resize(jobShellResizeRequest.getRows(), jobShellResizeRequest.getCols());
					break;
				case WORKSPACE_SHELL_OPEN:
					WorkspaceShellOpenData shellOpenData = SerializationUtils.deserialize(messageData);
					var shellId = shellOpenData.getShellId();
					var workspaceTask = workspaceServeTasks.get(shellOpenData.getToken());
					if (workspaceTask == null) {
						sendOutput(session, new WorkspaceShellOutputRequest(shellId, encodeBase64Error("Workspace not running")));
						break;
					}
					if (shellOpenData instanceof SandboxProvisionedShellOpenData) {
						var token = shellOpenData.getToken();
						var sandbox = sandboxWorkspaces.get(token);
						if (sandbox == null)
							throw new ExplicitException("Sandbox workspace not running");
						workspaceShellSessions.put(shellId, new WorkspaceShellSession(token, workspaceTask.serverUrl, shellId, session,
								sandbox.openShell(shellId, shellOpenData.getShellExecutable(), shellOpenData.getShellArgs()),
								sandbox::newWorkspaceTmux, () -> sandbox.closeShell(shellId)));
					} else if (shellOpenData instanceof DockerProvisionedShellOpenData dockerProvisionedShellOpenData) {
						var containerName = getWorkspaceContainerName(
								dockerProvisionedShellOpenData.getProvisionerName(),
								dockerProvisionedShellOpenData.getProjectId(),
								dockerProvisionedShellOpenData.getWorkspaceNumber());
						Commandline docker = newDocker(dockerProvisionedShellOpenData.getDockerSock());
						var shellExecutable = shellOpenData.getShellExecutable();
						var tmuxSocket = "onedev-" + shellId;
						docker.addArgs("exec", "-it", "--detach-keys=ctrl-z,z", "-w",
								WORKSPACE_PATH + "/work", containerName,
								"tmux");
						docker.addArgs(WorkspaceUtils.buildTmuxSessionArgs(shellId, shellExecutable, shellOpenData.getShellArgs(), Map.of()));
						var token = shellOpenData.getToken();
						workspaceShellSessions.put(shellId, new WorkspaceShellSession(token, workspaceTask.serverUrl, shellId, session, docker,
								() -> newDocker(dockerProvisionedShellOpenData.getDockerSock()).addArgs("exec", containerName, "tmux"),
								() -> WorkspaceUtils.killTmuxServer(docker, containerName, tmuxSocket)));
					} else {
						var shellProvisionedShellOpenData = (ShellProvisionedShellOpenData) shellOpenData;
						var tmuxExecutable = shellProvisionedShellOpenData.getTmuxExecutable();
						var workspaceDir = getWorkspaceDir(shellOpenData.getProjectId(), shellOpenData.getWorkspaceNumber());
						var envVars = buildShellProvisionedEnvVars(
								workspaceDir,
								shellProvisionedShellOpenData.getEnvVars(),
								shellProvisionedShellOpenData.getServerUrl(),
								shellOpenData.getToken());
						var tmux = WorkspaceUtils.newHostTmux(tmuxExecutable, envVars);
						tmux.addArgs(WorkspaceUtils.buildTmuxSessionArgs(shellId, shellOpenData.getShellExecutable(),
								shellOpenData.getShellArgs(), envVars))
								.workingDir(new File(workspaceDir, "work"));
						var token = shellOpenData.getToken();
						workspaceShellSessions.put(shellId, new WorkspaceShellSession(token, workspaceTask.serverUrl, shellId, session, tmux,
								() -> WorkspaceUtils.newHostTmux(tmuxExecutable, envVars), null));
					}
					break;
				case WORKSPACE_SHELL_TERMINATE:
					sessionId = new String(messageData, UTF_8);
					ShellSession workspaceShellSession = workspaceShellSessions.remove(sessionId);
					if (workspaceShellSession != null)
						workspaceShellSession.exit();
					break;
				case WORKSPACE_SHELL_INPUT:
					WorkspaceShellInputRequest workspaceShellInputRequest = SerializationUtils.deserialize(messageData);
					workspaceShellSession = workspaceShellSessions.get(workspaceShellInputRequest.getSessionId());
					if (workspaceShellSession != null)
						workspaceShellSession.writeToStdin(workspaceShellInputRequest.getData());
					break;
				case WORKSPACE_SHELL_RESIZE:
					WorkspaceShellResizeRequest workspaceShellResizeRequest = SerializationUtils.deserialize(messageData);
					workspaceShellSession = workspaceShellSessions.get(workspaceShellResizeRequest.getSessionId());
					if (workspaceShellSession != null)
						workspaceShellSession.resize(workspaceShellResizeRequest.getRows(), workspaceShellResizeRequest.getCols());
					break;
				default:
				}
			} catch (Exception e) {
				if (!Agent.logExpectedError(e, logger))
					logger.error("Error processing websocket message", e);
				try {
					session.disconnect();
				} catch (Exception ignored) {
				}
			}
			callback.succeed();
		} catch (Throwable t) {
			callback.fail(t);
		}
	}

	public static void onStopping() {
		logger.info("Exiting workspace shells...");
		for (var shellSession: workspaceShellSessions.values())
			shellSession.exit();
		
		logger.info("Exiting job shells...");
		for (var shellSession: jobShellSessions.values())
			shellSession.exit();
		
		logger.info("Cancelling running jobs...");
		for (var jobToken: jobThreads.keySet())
			cancelJob(jobToken);

		logger.info("Stopping workspaces...");
		for (var task: workspaceProvisionTasks.values()) {
			task.cancel(true);
			task.await();
		}		
		for (var task: workspaceServeTasks.values()) {
			task.cancel(true);
			task.await();
		}
	}
	
	private static RunningJob registerJob(String token, String serverUrl) {
		var job = new RunningJob(Thread.currentThread(), serverUrl);
		jobThreads.put(token, job);
		return job;
	}

	private static void cancelJob(String token) {
		var job = jobThreads.get(token);
		if (job != null)
			cancelJob(token, job);
	}

	private static void cancelJob(String token, RunningJob job) {
		jobThreads.computeIfPresent(token, (key, current) -> {
			if (current != job)
				return current;
			// Interrupt before removal so job completion cannot return the thread to the pool first.
			job.thread.interrupt();
			return null;
		});
	}
		
	private void resumeJob(JobResumeData jobResumeData) {
		File buildDir = getBuildDir(Agent.getTempDir(), jobResumeData.getProjectId(), 
				jobResumeData.getBuildNumber(), jobResumeData.getSubmitSequence());
		var sandbox = sandboxBuilds.get(buildDir);
		if (sandbox != null) {
			Bootstrap.executorService.execute(() -> {
				try {
					sandbox.resume(new TaskLogger() {
						@Override
						public void log(String message, String sessionId) {
							logger.info(message);
						}
					});
				} catch (Exception e) {
					logger.error("Unable to resume sandbox job", e);
				}
			});
			return;
		}
		if (buildDir.exists())
			JobHelper.resumeJob(buildDir);
	}
		
	@OnWebSocketClose
	public void onClose(int statusCode, String reason) {
		WebsocketUtils.onClose(session);

		if (reason != null)
			logger.debug("Websocket closed (status code: {}, reason: {})", statusCode, reason);
		else
			logger.debug("Websocket closed (status code: {})", statusCode);
		Agent.reconnect = true;

		while (!stopped) {
			thread.interrupt();
			// A failed heartbeat send may invoke this callback on the heartbeat thread itself.
			if (Thread.currentThread() == thread)
				break;
			try {
				Thread.sleep(1000); 
			} catch (InterruptedException ignored) {
			}
		}
	}
	
	private boolean executeSandboxJob(SandboxJobData data, TaskLogger jobLogger) {
		var controller = new SandboxJobController(Agent.sbxPath, data.getSettings());
		var buildDir = getBuildDir(Agent.getTempDir(), data.getProjectId(), data.getBuildNumber(), data.getSubmitSequence());
		var job = registerJob(data.getJobToken(), data.getServerUrl());
		sandboxJobs.put(data.getJobToken(), controller);
		sandboxBuilds.put(buildDir, controller);
		try {
			return controller.runJob(data, data.getServices(), Agent.getTrustCertsDir(), Agent.attributes, jobLogger);
		} finally {
			sandboxBuilds.remove(buildDir);
			sandboxJobs.remove(data.getJobToken());
			jobThreads.remove(data.getJobToken(), job);
		}
	}

	private boolean executeHostJob(Session session, HostJobData jobData, TaskLogger jobLogger) {
		File buildDir = getBuildDir(Agent.getTempDir(), jobData.getProjectId(), 
				jobData.getBuildNumber(), jobData.getSubmitSequence());
		File workDir = new File(buildDir, "work");
		
		File attributesDir = new File(buildDir, KubernetesHelper.ATTRIBUTES);
		FileUtils.createDir(attributesDir);

		for (Map.Entry<String, String> entry: Agent.attributes.entrySet()) {
			FileUtils.writeFile(new File(attributesDir, entry.getKey()), 
					entry.getValue(), UTF_8);
		}
		var job = registerJob(jobData.getJobToken(), jobData.getServerUrl());
		var cacheProvisioners = new ArrayList<CacheProvisioner>();
		boolean successful = false;
		boolean initializationCompleted = false;
		SecretMasker.push(jobData.getSecretMasker());
		try {
			FileUtils.createDir(workDir);

			jobLogger.log("Downloading job dependencies...");
			
			JobHelper.downloadDependencies(jobData.getServerUrl(),  jobData.getJobToken(),
					workDir, Agent.sslFactory);
						
			String messageData = jobData.getJobToken() + ":" + workDir.getAbsolutePath();
			new Message(MessageTypes.REPORT_JOB_WORKDIR, messageData).sendBy(session);

			CompositeFacade entryFacade = new CompositeFacade(jobData.getActions());

			initializationCompleted = true;
			successful = entryFacade.execute(new LeafHandler() {

				@Override
				public boolean execute(LeafFacade facade, List<Integer> position) {
					return runStep(position, jobLogger, () -> {
						runningSteps.put(jobData.getJobToken(), facade);
						try {
							return doExecute(facade, position);
						} finally {
							runningSteps.remove(jobData.getJobToken());
						}
					});
				}

				private boolean doExecute(LeafFacade facade, List<Integer> position) {
					if (facade instanceof CommandFacade commandFacade) {
                        if (commandFacade.getImage() != null) {
							throw new ExplicitException("This step can only be executed by server docker executor, "
									+ "remote docker executor, or kubernetes executor");
						}

						commandFacade.generatePauseCommand(buildDir);
						var commandDir = new File(buildDir, "command");
						FileUtils.createDir(commandDir);
						File stepScriptFile = new File(commandDir, "step-" + stringifyStepPosition(position) + commandFacade.getScriptExtension());
						try {
							FileUtils.writeStringToFile(
									stepScriptFile,
									commandFacade.normalizeCommands(replacePlaceholders(commandFacade.getCommands(), buildDir)),
									UTF_8);
						} catch (IOException e) {
							throw new RuntimeException(e);
						}

						var cmdline = new Commandline(commandFacade.getExecutable());
						cmdline.addArgs(commandFacade.getScriptOptions());
						cmdline.addArgs(stepScriptFile.getAbsolutePath());

						Map<String, String> envs = new HashMap<>();
						envs.put("ONEDEV_WORKDIR", workDir.getAbsolutePath());
						envs.putAll(commandFacade.getEnvMap());
						cmdline.workingDir(workDir).envs(envs);

						var result = cmdline.execute(
								AgentUtils.newInfoLogger(jobLogger), AgentUtils.newWarningLogger(jobLogger));
						if (result.getReturnCode() != 0) {
							jobLogger.error("Command exited with code " + result.getReturnCode());
							return false;
						}
					} else if (facade instanceof CheckoutFacade checkoutFacade) {
                        jobLogger.log("Checking out code...");

						Commandline git = new Commandline(Agent.gitPath);
						checkoutFacade.setupWorkingDir(git, workDir);

						var infoLogger = AgentUtils.newInfoLogger(jobLogger);
						var warningLogger = AgentUtils.newWarningLogger(jobLogger);

						initRepository(git, infoLogger, warningLogger);

						git.clearArgs();
						var cloneInfo = checkoutFacade.getCloneInfo();
						var trustCertsFile = new File(buildDir, "trust-certs.pem");
						setupGitCerts(git, Agent.getTrustCertsDir(), trustCertsFile,
								trustCertsFile.getAbsolutePath(), infoLogger, warningLogger);
						cloneInfo.setupGitAuth(git, buildDir, buildDir.getAbsolutePath(), 
								infoLogger, warningLogger);
						
						int cloneDepth = checkoutFacade.getCloneDepth();
						String branch = KubernetesHelper.ref2branch(jobData.getRefName());
						cloneRepository(git, cloneInfo.getCloneUrl(), cloneInfo.getCloneUrl(),
								branch, jobData.getCommitHash(), checkoutFacade.isWithLfs(),
								checkoutFacade.isWithSubmodules(), cloneDepth,
								AgentUtils.newInfoLogger(jobLogger), AgentUtils.newWarningLogger(jobLogger));
					} else if (facade instanceof SetupCacheFacade setupCacheFacade) {
                        for (var path: setupCacheFacade.getCacheConfig().getPaths()) {
							if (FilenameUtils.getPrefixLength(path) > 0)
								throw new ExplicitException("Host executor does not allow absolute cache path: " + path);
						}
						var cacheConfig = setupCacheFacade.getCacheConfig();
						var cacheProvisioner = newCacheProvisioner(jobData.getServerUrl(), jobData.getJobToken(), cacheConfig);
						cacheProvisioner.download(buildDir, jobLogger);
						cacheProvisioners.add(cacheProvisioner);
					} else if (facade instanceof ServerSideFacade serverSideFacade) {
                        return runServerStep(Agent.sslFactory,
								jobData.getServerUrl(), jobData.getJobToken(), position,
								serverSideFacade, buildDir, jobLogger);
					} else {
						throw new ExplicitException("Unexpected step type: " + facade.getClass());
					}
					return true;
				}

				@Override
				public void skip(LeafFacade facade, List<Integer> position) {
					jobLogger.log(JobHelper.buildStepSkipMessage(position));
				}
				
			}, new ArrayList<>());

			return successful;
		} finally {
			try {
				if (initializationCompleted)
					jobLogger.log(JobUtils.buildPhaseMessage(JobHelper.FINALIZATION));
				if (successful) {
					for (var cacheProvisioner : cacheProvisioners)
						cacheProvisioner.upload(buildDir, jobLogger);
				}
			} finally {
				SecretMasker.pop();
				jobThreads.remove(jobData.getJobToken(), job);
				synchronized (buildDir) {
					FileUtils.deletePath(buildDir, 5);
				}
			}
		}
	}

	private boolean executeDockerJob(Session session, DockerJobData jobData, TaskLogger jobLogger) {
		if (SystemUtils.IS_OS_WINDOWS) {
			throw new ExplicitException("Docker executor is not supported on Windows");
		}
		File hostBuildDir = getBuildDir(Agent.getTempDir(), jobData.getProjectId(), 
				jobData.getBuildNumber(), jobData.getSubmitSequence());
		File hostAttributesDir = new File(hostBuildDir, KubernetesHelper.ATTRIBUTES);
		FileUtils.createDir(hostAttributesDir);

		for (Map.Entry<String, String> entry: Agent.attributes.entrySet())
			FileUtils.writeFile(new File(hostAttributesDir, entry.getKey()), entry.getValue(), UTF_8);
		var dockerSettings = jobData.getSettings();
		var dockerSock = dockerSettings.getDockerSock();

		var job = registerJob(jobData.getJobToken(), jobData.getServerUrl());
		var cacheProvisioners = new ArrayList<CacheProvisioner>();
		boolean successful = false;
		boolean initializationCompleted = false;
		String network = jobData.getExecutorName() + "-" + jobData.getProjectId() + "-"
				+ jobData.getBuildNumber() + "-" + jobData.getSubmitSequence();
		boolean networkCreated = false;
		SecretMasker.push(jobData.getSecretMasker());
		try {
			jobLogger.log("Creating docker network '" + network + "'...");
			
			createNetwork(newDocker(dockerSock), network, dockerSettings.getNetworkOptions(), jobLogger);
			networkCreated = true;
			var docker = newDocker(dockerSock);
			for (var jobService: jobData.getServices()) {
				var registryLogins = merge(jobService.getRegistryLogins(), dockerSettings.getRegistryLogins());
				callWithRegistryLogins(docker, registryLogins, () -> {
					startService(docker, network, jobService, dockerSettings.getCpuLimit(),
							dockerSettings.getMemoryLimit(), jobLogger);
					return null;
				});
			}

			File hostWorkDir = new File(hostBuildDir, "work");
			FileUtils.createDir(hostWorkDir);

			jobLogger.log("Downloading job dependencies...");

			downloadDependencies(jobData.getServerUrl(), jobData.getJobToken(),
					hostWorkDir, Agent.sslFactory);

            var containerWorkDirPath = BUILD_PATH + "/work";
			var containerTrustCertsFilePath = BUILD_PATH + "/trust-certs.pem";

			String messageData = jobData.getJobToken() + ":" + containerWorkDirPath;
			new Message(MessageTypes.REPORT_JOB_WORKDIR, messageData).sendBy(session);

			CompositeFacade entryFacade = new CompositeFacade(jobData.getActions());
			var osIds = getOsIds(jobLogger);

			var stepContainerContext = new JobUtils.StepContainerContext(dockerSettings, network, hostBuildDir,
					cacheProvisioners, new HashSet<>(), path -> getHostPath(path, dockerSock),
					() -> newDocker(dockerSock), jobLogger);
			initializationCompleted = true;
			successful = entryFacade.execute(new LeafHandler() {

				private int runStepContainer(Commandline docker, String image, String runAs,
												@Nullable String entrypoint, List<String> arguments,
												Map<String, String> environments, @Nullable String workingDir,
												List<VolumeMountFacade> volumeMounts, List<Integer> position,
												boolean useTTY) {
					String containerName = network + "-step-" + stringifyStepPosition(position);
					jobContainerNames.put(jobData.getJobToken(), containerName);
					try {
						return JobUtils.runStepContainer(stepContainerContext, docker, containerName, image, runAs,
								entrypoint, arguments, environments, workingDir, volumeMounts, useTTY);
					} finally {
						jobContainerNames.remove(jobData.getJobToken());
					}
				}

				@Override
				public boolean execute(LeafFacade facade, List<Integer> position) {
					return runStep(position, jobLogger, () -> {
						runningSteps.put(jobData.getJobToken(), facade);
						try {
							return doExecute(facade, position);
						} finally {
							runningSteps.remove(jobData.getJobToken());
						}
					});
				}

				private boolean doExecute(LeafFacade facade, List<Integer> position) {
					if (facade instanceof CommandFacade) {
						CommandFacade commandFacade = ((CommandFacade) facade).replacePlaceholders(hostBuildDir);
						if (commandFacade.getImage() == null) {
							throw new ExplicitException("This step can only be executed by server host "
									+ "executor or remote host executor");
						}
						var entrypointArgs = getEntrypointArgs(hostBuildDir, commandFacade, position);
						var docker = newDocker(dockerSock);

						var registryLogins = merge(commandFacade.getRegistryLogins(), dockerSettings.getRegistryLogins());

						var runAs = commandFacade.getRunAs();
						if (SystemUtils.IS_OS_LINUX && !runAs.equals("0:0")) {
							jobLogger.log("Changing owner of build directory to container user...");
							changeOwner(docker, runAs, hostBuildDir, osIds, jobLogger);
						}
						try {
							int exitCode = callWithRegistryLogins(docker, registryLogins, () -> runStepContainer(
									docker, commandFacade.getImage(), runAs, "sh", entrypointArgs,
									commandFacade.getEnvMap(), null, List.of(), position,
									commandFacade.isUseTTY()));
							if (exitCode != 0) {
								jobLogger.error("Command exited with code " + exitCode);
								return false;
							}
						} finally {
							if (SystemUtils.IS_OS_LINUX && !osIds.equals("0:0")) {
								jobLogger.log("Changing owner of build directory to host user...");
								changeOwner(newDocker(dockerSock), osIds, hostBuildDir, osIds, jobLogger);
							}
						}
					} else if (facade instanceof BuildImageFacade buildImageFacade) {
                        var registryLogins = merge(buildImageFacade.getRegistryLogins(), dockerSettings.getRegistryLogins());
						var docker = newDocker(dockerSock);
						callWithRegistryLogins(docker, registryLogins, () -> {
							buildImage(docker, dockerSettings.getDockerBuilder(), buildImageFacade, hostBuildDir,
									dockerSettings.isAlwaysPullImage(), dockerSettings.isImageBuildEnabled(), jobData.getExecutorName(), jobLogger);
							return null;
						});
					} else if (facade instanceof RunImagetoolsFacade runImagetoolsFacade) {
                        var registryLogins = merge(runImagetoolsFacade.getRegistryLogins(), dockerSettings.getRegistryLogins());
						var docker = newDocker(dockerSock);
						callWithRegistryLogins(docker, registryLogins, () -> {
							runImagetools(docker, runImagetoolsFacade, hostBuildDir,
									dockerSettings.isImagetoolsEnabled(), jobData.getExecutorName(), jobLogger);
							return null;
						});
					} else if (facade instanceof PruneBuilderCacheFacade pruneBuilderCacheFacade) {
                        var docker = newDocker(dockerSock);
						callWithRegistryLogins(docker, new ArrayList<>(), () -> {
							pruneBuilderCache(docker, dockerSettings.getDockerBuilder(), pruneBuilderCacheFacade,
									hostBuildDir, dockerSettings.isBuilderCachePruneEnabled(), jobData.getExecutorName(), jobLogger);
							return null;
						});
					} else if (facade instanceof RunContainerFacade) {
						RunContainerFacade runContainerFacade = ((RunContainerFacade) facade).replacePlaceholders(hostBuildDir);

						List<String> arguments = new ArrayList<>();
						if (runContainerFacade.getArgs() != null)
							arguments.addAll(Arrays.asList(StringUtils.parseQuoteTokens(runContainerFacade.getArgs())));

						var docker = newDocker(dockerSock);
						var registryLogins = merge(runContainerFacade.getRegistryLogins(), dockerSettings.getRegistryLogins());
						var runAs = runContainerFacade.getRunAs();
						if (SystemUtils.IS_OS_LINUX && !runAs.equals("0:0")) {
							jobLogger.log("Changing owner of build directory to container user...");
							changeOwner(docker, runAs, hostBuildDir, osIds, jobLogger);
						}
						try {
							int exitCode = callWithRegistryLogins(docker, registryLogins, () -> runStepContainer(
									docker, runContainerFacade.getImage(), runAs, null, arguments,
                                    runContainerFacade.getEnvMap(), runContainerFacade.getWorkingDir(), runContainerFacade.getVolumeMounts(),
                                    position, runContainerFacade.isUseTTY()));
							if (exitCode != 0) {
								jobLogger.error("Container exited with code " + exitCode);
								return false;
							}
						} finally {
							if (SystemUtils.IS_OS_LINUX && !osIds.equals("0:0")) {
								jobLogger.log("Changing owner of build directory to host user...");
								changeOwner(newDocker(dockerSock), osIds, hostBuildDir, osIds, jobLogger);
							}
						}
					} else if (facade instanceof CheckoutFacade checkoutFacade) {
                        jobLogger.log("Checking out code...");

						Commandline git = new Commandline(Agent.gitPath);
						checkoutFacade.setupWorkingDir(git, hostWorkDir);

						var infoLogger = AgentUtils.newInfoLogger(jobLogger);
						var warningLogger = AgentUtils.newWarningLogger(jobLogger);

						initRepository(git, infoLogger, warningLogger);

						git.clearArgs();
						setupGitCerts(git, Agent.getTrustCertsDir(),
								new File(hostBuildDir, "trust-certs.pem"),
								containerTrustCertsFilePath, infoLogger, warningLogger);

						CloneInfo cloneInfo = checkoutFacade.getCloneInfo();
						cloneInfo.setupGitAuth(git, hostBuildDir, BUILD_PATH, infoLogger, warningLogger);

						int cloneDepth = checkoutFacade.getCloneDepth();

						String cloneUrl = checkoutFacade.getCloneInfo().getCloneUrl();
						String commitHash = jobData.getCommitHash();

						String branch = KubernetesHelper.ref2branch(jobData.getRefName());

						cloneRepository(git, cloneUrl, cloneUrl, branch, commitHash,
								checkoutFacade.isWithLfs(), checkoutFacade.isWithSubmodules(), cloneDepth,
								infoLogger, warningLogger);
					} else if (facade instanceof SetupCacheFacade setupCacheFacade) {
                        var cacheConfig = setupCacheFacade.getCacheConfig();
						var cacheProvisioner = newCacheProvisioner(jobData.getServerUrl(), jobData.getJobToken(), cacheConfig);
						cacheProvisioner.download(hostBuildDir, jobLogger);
						cacheProvisioners.add(cacheProvisioner);
					} else if (facade instanceof ServerSideFacade serverSideFacade) {
                        return runServerStep(Agent.sslFactory,
								jobData.getServerUrl(), jobData.getJobToken(), position,
								serverSideFacade, hostBuildDir, jobLogger);
					} else {
						throw new ExplicitException("Unexpected step type: " + facade.getClass());
					}
					return true;
				}

				@Override
				public void skip(LeafFacade facade, List<Integer> position) {
					jobLogger.log(JobHelper.buildStepSkipMessage(position));
				}

			}, new ArrayList<>());

			return successful;
		} finally {
			try {
				if (initializationCompleted)
					jobLogger.log(JobUtils.buildPhaseMessage(JobHelper.FINALIZATION));
				if (successful) {
					for (var cacheProvisioner : cacheProvisioners)
						cacheProvisioner.upload(hostBuildDir, jobLogger);
				}
			} finally {
				try {
					if (networkCreated)
						deleteNetwork(newDocker(dockerSock), network, jobLogger);
				} finally {
					SecretMasker.pop();
					jobThreads.remove(jobData.getJobToken(), job);
					synchronized (hostBuildDir) {
						FileUtils.deletePath(hostBuildDir, 5);
					}
				}
			}
		}
	}

	private void testHostExecutor(Session session, TestHostJobData jobData) {
		var job = registerJob(jobData.getToken(), jobData.getServerUrl());
		try {
			TaskLogger jobLogger = newTaskLogger(session, jobData.getToken());
			testServerConnection(jobData.getServerUrl(), jobData.getToken(), Agent.sslFactory, jobLogger);
			testHost(null, jobLogger);
		} finally {
			jobThreads.remove(jobData.getToken(), job);
		}
	}

	private CacheProvisioner newCacheProvisioner(String serverUrl, String jobToken, CacheConfigFacade config) {
		return new CacheProvisioner(config) {

			private static final String API_PATH = "~api/worker/job-cache";

			@Override
			protected CacheAvailability download(String key, @Nullable String checksum,
					String path, File pathDir) {
				return KubernetesHelper.downloadCache(serverUrl, API_PATH, jobToken,
						key, checksum, path, pathDir, Agent.sslFactory);
			}

			@Override
			protected boolean upload(CacheConfigFacade config, String path, File pathDir, List<String> excludes) {
				return KubernetesHelper.uploadCache(serverUrl, API_PATH, jobToken,
						config, path, pathDir, excludes, Agent.sslFactory);
			}

		};
	}
	
	private void testDockerExecutor(Session session, TestDockerJobData jobData) {
		if (SystemUtils.IS_OS_WINDOWS) {
			throw new ExplicitException("Docker executor is not supported on Windows");
		}
		var dockerSock = jobData.getDockerSock();
		Commandline docker = newDocker(dockerSock);
		var job = registerJob(jobData.getToken(), jobData.getServerUrl());
		try {
			TaskLogger jobLogger = newTaskLogger(session, jobData.getToken());
			testServerConnection(jobData.getServerUrl(), jobData.getToken(), Agent.sslFactory, jobLogger);
			RuntimeTestUtils.testDocker(docker, jobData, path -> getHostPath(path, dockerSock), jobLogger);
		} finally {
			jobThreads.remove(jobData.getToken(), job);
		}
	}

	private void testDockerWorkspace(Session session, TestDockerWorkspaceData workspaceData) {
		if (SystemUtils.IS_OS_WINDOWS) {
			throw new ExplicitException("Docker workspace is not supported on Windows");
		}
		var dockerSock = workspaceData.getDockerSock();
		Commandline docker = newDocker(dockerSock);
		TaskLogger workspaceLogger = newTaskLogger(session, workspaceData.getToken());
		testServerConnection(workspaceData.getServerUrl(), workspaceData.getToken(), Agent.sslFactory, workspaceLogger);
		RuntimeTestUtils.testDocker(docker, workspaceData, path -> getHostPath(path, dockerSock), workspaceLogger);
		RuntimeTestUtils.testDockerServerConnection(docker, workspaceData.getRegistryLogins(),
				workspaceData.getServerUrl(), workspaceData.getToken(), workspaceData.getDockerOptions(),
				Agent.sslFactory, workspaceLogger);
	}

	private void testHostWorkspace(Session session, TestHostWorkspaceData workspaceData) {
		TaskLogger workspaceLogger = newTaskLogger(session, workspaceData.getToken());
		testServerConnection(workspaceData.getServerUrl(), workspaceData.getToken(), Agent.sslFactory, workspaceLogger);
		var tmuxExecutable = workspaceData.getTmuxExecutable();
		if (tmuxExecutable == null)
			tmuxExecutable = "tmux";
		testHost(new Commandline(tmuxExecutable), workspaceLogger);
	}

	private String getWorkspaceContainerName(String provisionerName, Long projectId, Long workspaceNumber) {
		return "workspace-" + provisionerName + "-" + projectId + "-" + workspaceNumber;
	}
	
	private WorkspaceProvisioned provisionSandboxWorkspace(Session session, ProvisionSandboxWorkspaceData data) {
		var ready = new java.util.concurrent.CompletableFuture<WorkspaceProvisioned>();
		var task = new WorkspaceTask<Void>(data.settings().serverUrl(), () -> {
			var controller = new SandboxWorkspaceController(Agent.sbxPath, data, newTaskLogger(session, data.token()));
			try {
				var provisioned = controller.provisionWorkspace(Agent.getTrustCertsDir(), Agent.ipAddress);
				sandboxWorkspaces.put(data.token(), controller);
				ready.complete(provisioned);
				controller.awaitRunner(() -> workspaceUploads.contains(data.token()));
				return null;
			} catch (Throwable e) {
				ready.completeExceptionally(e);
				throw e;
			} finally {
				sandboxWorkspaces.remove(data.token(), controller);
			}
		}) {
			@Override
			protected void done() {
				super.done();
				if (isCancelled())
					ready.completeExceptionally(new java.util.concurrent.CancellationException());
			}
		};
		// Register before scheduling so stop/housekeeping also cancels tasks not yet started.
		workspaceServeTasks.put(data.token(), task);
		try {
			Bootstrap.executorService.execute(task);
			return ready.get();
		} catch (InterruptedException | ExecutionException e) {
			task.cancel(true);
			task.await();
			throw new RuntimeException(e);
		}
	}

	private SandboxWorkspaceController getSandboxWorkspace(String token) {
		var sandbox = sandboxWorkspaces.get(token);
		if (sandbox == null)
			throw new ExplicitException("Sandbox workspace not running");
		return sandbox;
	}

	private WorkspaceProvisioned provisionDockerWorkspace(Session session, ProvisionDockerWorkspaceData data) {
		if (SystemUtils.IS_OS_WINDOWS) {
			throw new ExplicitException("Docker workspace is not supported on Windows");
		}
		var provisionTask = new WorkspaceTask<>(data.getServerUrl(), () -> {
            var token = data.getWorkspaceToken();
            var dockerSettings = data.getDockerSettings();

            var workspaceLogger = newTaskLogger(session, token);
            var dockerSock = dockerSettings.getDockerSock();
            var containerName = getWorkspaceContainerName(data.getProvisionerName(), data.getProjectId(), data.getWorkspaceNumber());
            var initContainerName = containerName + "-user-data-init";
            // Stop containers left by a crash before accessing their writable workspace on the host.
            WorkspaceUtils.deleteContainerIfExist(newDocker(dockerSock), containerName, workspaceLogger);
            WorkspaceUtils.deleteContainerIfExist(newDocker(dockerSock), initContainerName, workspaceLogger);

            var workspaceDir = getWorkspaceDir(data.getProjectId(), data.getWorkspaceNumber());
            FileUtils.createDir(workspaceDir);

            var osIds = getOsIds(workspaceLogger);

            if (SystemUtils.IS_OS_LINUX && !osIds.equals("0:0")) {
                workspaceLogger.log("Changing owner of workspace directory to host user...");
                var docker = newDocker(dockerSock);
                changeOwner(docker, osIds, workspaceDir, osIds, workspaceLogger);
            }

            var allRegistryLogins = merge(new ArrayList<>(), dockerSettings.getRegistryLogins());

            setupRepository(workspaceDir, data.getGitSettings(), WORKSPACE_PATH, workspaceLogger);

            var trustCertsFile = new File(workspaceDir, "trust-certs.pem");
            var envVars = buildEnvVars(
                    dockerSettings.getEnvVars(),
                    data.getServerUrl(),
                    data.getWorkspaceToken(),
                    trustCertsFile.exists() ? WORKSPACE_PATH + "/trust-certs.pem" : null,
                    WORKSPACE_PATH + "/work");

            var cacheProvisioners = new ArrayList<CacheProvisioner>();
            for (var cacheConfig : data.getCacheConfigs()) {
                var cacheProvisioner = KubernetesHelper.newCacheProvisioner(data.getServerUrl(),
                        "~api/worker/workspace-cache", data.getWorkspaceToken(),
                        cacheConfig, Agent.getTrustCertsDir());
                cacheProvisioner.download(workspaceDir, workspaceLogger, true);
                cacheProvisioners.add(cacheProvisioner);
            }

            var userDataProvisioner = newUserDataProvisioner(data.getServerUrl(), data.getWorkspaceToken(), data.getUserDatas());
            userDataProvisioner.download(workspaceDir, workspaceLogger);

            var configFileProvisioner = new ConfigFileProvisioner(data.getConfigFiles());
            configFileProvisioner.provision(workspaceDir, workspaceLogger);

            var scriptConfig = data.getScriptConfig();
            var entrypointArgs = WorkspaceHelper.buildEntrypointArgs(scriptConfig, true);
            WorkspaceHelper.writeScripts(workspaceDir, scriptConfig);

            var containerReadyFile = new File(workspaceDir, CONTAINER_READY_FILE);
            if (containerReadyFile.exists())
                FileUtils.deletePath(containerReadyFile);

            var runAs = dockerSettings.getRunAs();
            var docker = newDocker(dockerSock);
            if (SystemUtils.IS_OS_LINUX && !runAs.equals("0:0")) {
                workspaceLogger.log("Changing owner of workspace directory to container user...");
                changeOwner(docker, runAs, workspaceDir, osIds, workspaceLogger);
            }

            try {
                var userDataInitEntrypointArgs = data.getUserDataInitEntrypointArgs();
                if (userDataInitEntrypointArgs != null) {
                    workspaceLogger.log("Initializing new user data...");
                    callWithRegistryLogins(docker, allRegistryLogins, () -> {
                        WorkspaceUtils.setCommonDockerRunOptions(docker, initContainerName, runAs, dockerSettings.isAlwaysPullImage(),
                                dockerSettings.getCpuLimit(), dockerSettings.getMemoryLimit());
                        docker.processKiller(newDockerKiller(newDocker(dockerSock), initContainerName, workspaceLogger));
                        docker.addArgs("-v", getHostPath(workspaceDir.getAbsolutePath(), dockerSock) + ":" + WORKSPACE_PATH);
                        docker.addArgs("--entrypoint", "sh", dockerSettings.getImage(), "-c", userDataInitEntrypointArgs);
                        docker.execute(AgentUtils.newInfoLogger(workspaceLogger), AgentUtils.newWarningLogger(workspaceLogger)).checkReturnCode();
                        return null;
                    });
                }

                var serveTask = newWorkspaceServeTask(token, data.getServerUrl(), () -> {
                    try {
                        workspaceLogger.log("Starting docker container...");
                        callWithRegistryLogins(docker, allRegistryLogins, () -> {
                            WorkspaceUtils.setCommonDockerRunOptions(docker, containerName, runAs,
                                    dockerSettings.isAlwaysPullImage() && userDataInitEntrypointArgs == null,
                                    dockerSettings.getCpuLimit(), dockerSettings.getMemoryLimit());
                            docker.processKiller(newDockerKiller(newDocker(dockerSock), containerName, workspaceLogger));

                            if (!dockerSettings.getContainerPorts().isEmpty()) {
                                for (var containerPort : dockerSettings.getContainerPorts())
                                    docker.addArgs("--expose", String.valueOf(containerPort));
                                docker.addArgs("-P");
                            }
                            docker.addArgs("-v", getHostPath(workspaceDir.getAbsolutePath(), dockerSock) + ":" + WORKSPACE_PATH);

                            for (var cacheProvisioner : cacheProvisioners)
                                cacheProvisioner.mountVolumes(docker, workspaceDir, path -> getHostPath(path, dockerSock));

                            userDataProvisioner.mountVolumes(docker, workspaceDir, path -> getHostPath(path, dockerSock));

                            configFileProvisioner.mountVolumes(docker, workspaceDir, path -> getHostPath(path, dockerSock));

                            if (dockerSettings.isMountDockerSock()) {
                                if (dockerSock != null)
                                    docker.addArgs("-v", dockerSock + ":/var/run/docker.sock");
                                else
                                    docker.addArgs("-v", "/var/run/docker.sock:/var/run/docker.sock");
                            }
                            if (dockerSettings.getRunOptions() != null)
                                docker.addArgs(StringUtils.parseQuoteTokens(dockerSettings.getRunOptions()));

                            for (var entry : envVars.entrySet())
                                docker.addArgs("-e", entry.getKey() + "=" + entry.getValue());

                            docker.addArgs("--entrypoint", "sh", dockerSettings.getImage(), "-c", entrypointArgs);

                            var result = docker.execute(AgentUtils.newInfoLogger(workspaceLogger), AgentUtils.newWarningLogger(workspaceLogger));
                            if (result.getReturnCode() != 0) {
                                throw new ExplicitException(
                                        "Docker container exited with code " + result.getReturnCode());
                            }
                            return null;
                        });
                        return null;
                    } finally {
                        if (SystemUtils.IS_OS_LINUX && !osIds.equals("0:0") && workspaceDir.exists())
                            changeOwner(newDocker(dockerSock), osIds, workspaceDir, osIds, workspaceLogger);
                        if (workspaceUploads.contains(token))
                            upload(workspaceDir, userDataProvisioner, cacheProvisioners, workspaceLogger);
                    }
                });
                workspaceServeTasks.put(data.getWorkspaceToken(), serveTask);
                Bootstrap.executorService.execute(serveTask);

                try {
                    awaitContainerReady(serveTask, containerReadyFile);

                    Map<Integer, Integer> portMappings;
                    if (!dockerSettings.getContainerPorts().isEmpty())
                        portMappings = getPublishedPorts(newDocker(dockerSock), containerName, dockerSettings.getContainerPorts());
                    else
                        portMappings = new HashMap<>();
                    var tailscaleIp = getTailscaleIp(newDocker(dockerSock), containerName,
                            data.getScriptConfig(), dockerSettings.getContainerPorts());
                    return new WorkspaceProvisioned(data.getWorkspaceToken(), Agent.ipAddress,
                            tailscaleIp, portMappings);
                } catch (Throwable t) {
                    serveTask.cancel(true);
                    throw t;
                }
            } catch (Throwable t) {
                if (SystemUtils.IS_OS_LINUX && !osIds.equals("0:0"))
                    changeOwner(newDocker(dockerSock), osIds, workspaceDir, osIds, workspaceLogger);
                throw t;
            }
        });

		workspaceProvisionTasks.put(data.getWorkspaceToken(), provisionTask);
		try {
			Bootstrap.executorService.execute(provisionTask);
			provisionTask.await();
			return provisionTask.get();
		} catch (InterruptedException | ExecutionException e) {
			throw new RuntimeException(e);
		} finally {
			workspaceProvisionTasks.remove(data.getWorkspaceToken(), provisionTask);
		}
	}

	private Map<String, String> buildShellProvisionedEnvVars(
			File workspaceDir, Map<String, String> customEnvVars, 
			String serverUrl, String workspaceToken) {
		var trustCertsFile = new File(workspaceDir, "trust-certs.pem");
        return buildEnvVars(
                customEnvVars,
                serverUrl,
                workspaceToken,
                trustCertsFile.exists()? trustCertsFile.getAbsolutePath(): null,
                new File(workspaceDir, "work").getAbsolutePath());
	}

	private void provisionHostWorkspace(Session session, ProvisionHostWorkspaceData data) {
		var token = data.getWorkspaceToken();

		var provisionTask = new WorkspaceTask<Void>(data.getServerUrl(), () -> {
			var workspaceLogger = newTaskLogger(session, token);
			var workspaceDir = getWorkspaceDir(data.getProjectId(), data.getWorkspaceNumber());
			FileUtils.createDir(workspaceDir);

			setupRepository(workspaceDir, data.getGitSettings(), workspaceDir.getAbsolutePath(), workspaceLogger);			

			var envVars = buildShellProvisionedEnvVars(workspaceDir, data.getEnvVars(), 
					data.getServerUrl(), data.getWorkspaceToken());

			var cacheProvisioners = new ArrayList<CacheProvisioner>();
			for (var cacheConfig : data.getCacheConfigs()) {
				for (var path : cacheConfig.getPaths()) {
					if (FilenameUtils.getPrefixLength(path) > 0)
						throw new ExplicitException("Host provisioner does not allow absolute cache path: " + path);
				}	
				var cacheProvisioner = KubernetesHelper.newCacheProvisioner(data.getServerUrl(),
						"~api/worker/workspace-cache", data.getWorkspaceToken(),
						cacheConfig, Agent.getTrustCertsDir());
				cacheProvisioner.download(workspaceDir, workspaceLogger, true);
				cacheProvisioners.add(cacheProvisioner);
			}

			var scriptConfig = data.getScriptConfig();
			setupShellProvisioned(scriptConfig, workspaceDir, envVars, workspaceLogger);

			var serveTask = newWorkspaceServeTask(token, data.getServerUrl(), () -> {
				try {
					new CountDownLatch(1).await();
					return null;
				} finally {
					teardownShellProvisioned(scriptConfig, workspaceDir, envVars, workspaceLogger);
					if (workspaceUploads.contains(token)) {
						for (var cacheProvisioner : cacheProvisioners)
							cacheProvisioner.upload(workspaceDir, workspaceLogger);
					}
				}
			});
			workspaceServeTasks.put(token, serveTask);
			Bootstrap.executorService.execute(serveTask);
			return null;
		});
		workspaceProvisionTasks.put(token, provisionTask);
		try {
			Bootstrap.executorService.execute(provisionTask);
			provisionTask.await();
		} finally {
			workspaceProvisionTasks.remove(token, provisionTask);
		}
	}

	private static WorkspaceTask<Void> newWorkspaceServeTask(String token, String serverUrl, Callable<Void> callable) {
		return new WorkspaceTask<>(serverUrl, callable) {
			@Override
			public void run() {
				try {
					super.run();
				} finally {
					workspaceServeTasks.remove(token, this);
				}
			}
		};
	}

	private void awaitWorkspace(String token) {
		var task = workspaceServeTasks.get(token);
		if (task != null) {
			task.await();
			try {
				task.get();
			} catch (InterruptedException | ExecutionException e) {
				throw new RuntimeException(e);
			}
		}
	}

	private TaskLogger newTaskLogger(Session session, String token) {
		return new TaskLogger() {
			@Override
			public void log(String message, String sessionId) {
				try {
					Agent.log(session, token, message, sessionId);
				} catch (Exception ignored) {
				}
			}
		};
	}

	private GitExecutionResult executeWorkspaceGit(WorkspaceGitCommandRequest request) {
		return switch (request.getProvisionMode()) {
			case DOCKER -> {
				var containerName = getWorkspaceContainerName(request.getProvisionerName(), request.getProjectId(), request.getWorkspaceNumber());
				yield WorkspaceUtils.executeGit(request.getDockerSock(), containerName, request.getGitArgs());
			}
			case HOST -> WorkspaceUtils.executeGit(
					new File(getWorkspaceDir(request.getProjectId(), request.getWorkspaceNumber()), "work"),
					request.getGitArgs());
			case SANDBOX -> getSandboxWorkspace(request.getWorkspaceToken()).executeGit(request.getGitArgs());
		};
	}

	private FileData readWorkspaceFileData(WorkspaceFileDataRequest request) {
		return switch (request.getProvisionMode()) {
			case DOCKER -> {
				var containerName = getWorkspaceContainerName(request.getProvisionerName(), request.getProjectId(), request.getWorkspaceNumber());
				yield WorkspaceUtils.readFileData(newDocker(request.getDockerSock()), containerName,
						WORKSPACE_PATH + "/work", request.getPath());
			}
			case HOST -> WorkspaceUtils.readFileData(
					getWorkspaceDir(request.getProjectId(), request.getWorkspaceNumber()), request.getPath());
			case SANDBOX -> getSandboxWorkspace(request.getWorkspaceToken()).readFile(request.getPath());
		};
	}

	public static void houseKeeper() {
		try {
			var provisioning = Map.copyOf(workspaceProvisionTasks);
			var serving = Map.copyOf(workspaceServeTasks);
			var workspaceShells = Map.copyOf(workspaceShellSessions);
			var activeWorkspaces = new HashMap<String, String>();
			provisioning.forEach((token, task) -> activeWorkspaces.put(token, task.serverUrl));
			serving.forEach((token, task) -> activeWorkspaces.put(token, task.serverUrl));
			for (var shell : workspaceShells.values())
				activeWorkspaces.put(shell.getWorkspaceToken(), shell.getServerUrl());

			activeWorkspaces.entrySet().removeIf(entry ->
					!WorkspaceUtils.isWorkspaceActive(entry.getValue(), entry.getKey(), Agent.sslFactory));

			provisioning.forEach((token, task) -> {
				if (!activeWorkspaces.containsKey(token) && workspaceProvisionTasks.remove(token, task))
					task.cancel(true);
			});
			serving.forEach((token, task) -> {
				if (!activeWorkspaces.containsKey(token) && workspaceServeTasks.remove(token, task))
					task.cancel(true);
			});
			workspaceShells.forEach((id, shell) -> {
				if (!activeWorkspaces.containsKey(shell.getWorkspaceToken()) && workspaceShellSessions.remove(id, shell))
					shell.exit();
			});

			var jobs = Map.copyOf(jobThreads);
			var jobShells = Map.copyOf(jobShellSessions);
			var activeJobs = new HashMap<String, String>();
			jobs.forEach((token, job) -> activeJobs.put(token, job.serverUrl));
			for (var shell : jobShells.values())
				activeJobs.putIfAbsent(shell.getJobToken(), shell.getServerUrl());

			// Finish the status checks before cancelling anything. A failed request aborts this pass.
			activeJobs.entrySet().removeIf(entry ->
					!JobUtils.isJobRunning(entry.getValue(), entry.getKey(), Agent.sslFactory));

			jobs.forEach((token, job) -> {
				if (!activeJobs.containsKey(token))
					cancelJob(token, job);
			});
			jobShells.forEach((id, shell) -> {
				if (!activeJobs.containsKey(shell.getJobToken()) && jobShellSessions.remove(id, shell))
					shell.exit();
			});
		} catch (Throwable t) {
			logger.warn("Error running house keeping", t);
		}
	}

	private void stopWorkspace(String token) {
		var task = workspaceProvisionTasks.get(token);
		if (task != null) {
			task.cancel(true);
			task.await();
		}
		task = workspaceServeTasks.get(token);
		if (task != null) {
			task.cancel(true);
			task.await();
		}
	}

	private void deleteWorkspace(WorkspaceDeleteRequest request) {
		switch (request.getProvisionMode()) {
			case HOST, DOCKER -> {
				var workspaceDir = getWorkspaceDir(request.getProjectId(), request.getWorkspaceNumber());
				if (workspaceDir.exists())
					FileUtils.deletePath(workspaceDir, 5);
			}
			case SANDBOX -> SandboxWorkspaceController.deleteSandbox(Agent.sbxPath,
					SandboxWorkspaceController.getSandboxName(request.getProjectId(), request.getWorkspaceNumber()),
					new TaskLogger() {
						@Override
						public void log(String message, String sessionId) {
							logger.info(message);
						}
					});
		}
	}

	private static File getWorkspaceDir(Long projectId, Long workspaceNumber) {
		return new File(new File(Agent.getWorkDir(), "workspaces"),
				projectId + "/" + workspaceNumber);
	}

	private UserDataProvisioner newUserDataProvisioner(String serverUrl, String workspaceToken,
			List<UserDataFacade> userDatas) {
		return new UserDataProvisioner(userDatas) {

			@Override
			protected void download(String key, String path, File pathFile) {
				WorkspaceHelper.downloadUserData(serverUrl, workspaceToken, key, path, pathFile, Agent.sslFactory);
			}

			@Override
			protected void upload(String key, String path, File pathFile, List<String> excludes) {
				WorkspaceHelper.uploadUserData(serverUrl, workspaceToken, key, path, pathFile, excludes, Agent.sslFactory);
			}

			@Override
			protected void notifyUploaded(String key) {
				WorkspaceHelper.notifyUserDataUploaded(serverUrl, workspaceToken, key, Agent.sslFactory);
			}

		};
	}

	private Serializable service(Serializable request) {
		try {
			if (request instanceof LogRequest) { 
				return (Serializable) LogRequest.readLog(new File(Agent.installDir, "logs/agent.log"));
			} else if (request instanceof DockerJobData dockerJobData) { 
				var jobLogger = newTaskLogger(session, dockerJobData.getJobToken());
				return executeDockerJob(session, dockerJobData, jobLogger);
			} else if (request instanceof TestDockerJobData testDockerJobData) {
				testDockerExecutor(session, testDockerJobData);
				return true;
			} else if (request instanceof TestDockerWorkspaceData testDockerWorkspaceData) {
				testDockerWorkspace(session, testDockerWorkspaceData);
				return true;
			} else if (request instanceof TestSandboxWorkspaceData sandboxTest) {
				var job = registerJob(sandboxTest.getToken(), sandboxTest.getServerUrl());
				try {
					SandboxWorkspaceController.testSandbox(Agent.sbxPath, sandboxTest.getSettings(), Agent.getTrustCertsDir(),
							newTaskLogger(session, sandboxTest.getToken()));
					return true;
				} finally {
					jobThreads.remove(sandboxTest.getToken(), job);
				}
			} else if (request instanceof TestHostWorkspaceData testHostWorkspaceData) {
				testHostWorkspace(session, testHostWorkspaceData);
				return true;
			} else if (request instanceof SandboxJobData sandboxJobData) {
				return executeSandboxJob(sandboxJobData, newTaskLogger(session, sandboxJobData.getJobToken()));
			} else if (request instanceof TestSandboxJobData testSandboxJobData) {
				var job = registerJob(testSandboxJobData.getToken(), testSandboxJobData.getServerUrl());
				try {
					new SandboxJobController(Agent.sbxPath, testSandboxJobData.getSettings()).testSandbox(testSandboxJobData.getImage(), Agent.getTrustCertsDir(),
							newTaskLogger(session, testSandboxJobData.getToken()));
					return true;
				} finally {
					jobThreads.remove(testSandboxJobData.getToken(), job);
				}
			} else if (request instanceof HostJobData hostJobData) {
				var jobLogger = newTaskLogger(session, hostJobData.getJobToken());
				return executeHostJob(session, hostJobData, jobLogger);
			} else if (request instanceof TestHostJobData testHostJobData) {
				testHostExecutor(session, testHostJobData);
				return true;
			} else if (request instanceof ProvisionSandboxWorkspaceData sandboxData) {
				return provisionSandboxWorkspace(session, sandboxData);
			} else if (request instanceof ProvisionDockerWorkspaceData provisionWorkspaceData) {
				return provisionDockerWorkspace(session, provisionWorkspaceData);
			} else if (request instanceof ProvisionHostWorkspaceData provisionWorkspaceData) {
				provisionHostWorkspace(session, provisionWorkspaceData);
				return null;
			} else if (request instanceof WorkspaceAwaitRequest awaitRequest) {
				awaitWorkspace(awaitRequest.getToken());
				return null;
			} else if (request instanceof StopWorkspaceRequest stopRequest) {
				var token = stopRequest.getToken();
				if (stopRequest.isUploadData())
					workspaceUploads.add(token);
				try {
					stopWorkspace(token);
				} finally {
					workspaceUploads.remove(token);
				}
				return null;
			} else if (request instanceof WorkspaceTmuxRequest tmuxRequest) {
				var shell = workspaceShellSessions.get(tmuxRequest.shellId());
				if (shell == null)
					throw new ExplicitException("Workspace terminal is closed");
				return shell.executeTmux(tmuxRequest.args());
			} else if (request instanceof WorkspaceGitCommandRequest gitRequest) {
				return executeWorkspaceGit(gitRequest);
			} else if (request instanceof WorkspaceFileDataRequest fileDataRequest) {
				return readWorkspaceFileData(fileDataRequest);
			} else if (request instanceof WorkspaceDeleteRequest deleteRequest) {
				deleteWorkspace(deleteRequest);
				return null;
			} else { 
				throw new ExplicitException("Unknown request: " + request.getClass());
			}
		} catch (Throwable e) {
			if (ExceptionUtils.find(e, CancellationException.class) == null)
				logger.error("Error handling websocket request", e);
			return e;
		}
	}

	public static void sendOutput(Session agentSession, ShellOutputRequest shellOutputRequest) {
		MessageTypes messageType;
		if (shellOutputRequest instanceof JobShellOutputRequest) 
			messageType = MessageTypes.JOB_SHELL_OUTPUT;
		else 
			messageType = MessageTypes.WORKSPACE_SHELL_OUTPUT;
		new Message(messageType, shellOutputRequest).sendBy(agentSession);
	}

    @OnWebSocketError
    public void onError(Throwable t) {
    	if (!Agent.logExpectedError(t, logger))
    		logger.error("Websocket error", t);
    	Agent.reconnect = true;
    }
    
	@Override
	public void run() {
		Message message = new Message(MessageTypes.HEART_BEAT, new byte[0]);
		while (true) {
			try {
				Thread.sleep(Agent.SOCKET_IDLE_TIMEOUT/3);
			} catch (InterruptedException e) {
				break;
			}
			try {
				message.sendBy(session);
			} catch (Throwable e) {
				logger.error("Error pinging server", e);
				try {
					session.disconnect();
				} catch (Throwable ignored) {
				}
			}
		}
		stopped = true;
	}
	
}
