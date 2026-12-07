package com.github.xstibo.pdsoe.mcp.tools;

import io.modelcontextprotocol.server.McpServerFeatures.AsyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema;
import org.eclipse.core.resources.IFile;
import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.resources.IncrementalProjectBuilder;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.resources.WorkspaceJob;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.resources.IMarker;
import org.eclipse.core.runtime.jobs.IJobChangeEvent;
import org.eclipse.core.runtime.jobs.JobChangeAdapter;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.commands.Command;
import org.eclipse.core.commands.ParameterizedCommand;
import org.eclipse.core.expressions.EvaluationContext;
import org.eclipse.core.expressions.IEvaluationContext;
import org.eclipse.jface.text.IDocument;
import org.eclipse.jface.viewers.IStructuredSelection;
import org.eclipse.jface.viewers.StructuredSelection;
import org.eclipse.swt.widgets.Display;
import org.eclipse.ui.ISources;
import org.eclipse.ui.IWorkbench;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.commands.ICommandService;
import org.eclipse.ui.console.ConsolePlugin;
import org.eclipse.ui.console.IConsole;
import org.eclipse.ui.console.IConsoleManager;
import org.eclipse.ui.console.MessageConsole;
import org.eclipse.ui.handlers.IHandlerService;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;

import static com.github.xstibo.pdsoe.mcp.tools.ToolSupport.ABL_BUILDER_ID;
import static com.github.xstibo.pdsoe.mcp.tools.ToolSupport.collectMarkers;
import static com.github.xstibo.pdsoe.mcp.tools.ToolSupport.describe;
import static com.github.xstibo.pdsoe.mcp.tools.ToolSupport.error;
import static com.github.xstibo.pdsoe.mcp.tools.ToolSupport.param;
import static com.github.xstibo.pdsoe.mcp.tools.ToolSupport.resolveFile;
import static com.github.xstibo.pdsoe.mcp.tools.ToolSupport.resolveProject;
import static com.github.xstibo.pdsoe.mcp.tools.ToolSupport.result;

/** Diagnostics and build tools: problem markers, project/file builds, clean, console output. */
public class DiagnosticsTools implements ToolProvider {

    @Override
    public String domain() {
        return "Diagnostics & build";
    }

    @Override
    public List<AsyncToolSpecification> tools() {
        return List.of(getMarkersTool(), getMarkersForFileTool(), buildProjectTool(),
            buildFileTool(), cleanProjectTool(), rebuildFilesWithErrorsTool(), getConsoleOutputTool());
    }

    public AsyncToolSpecification buildProjectTool() {
        McpSchema.Tool tool = McpSchema.Tool.builder()
            .name("build_project")
            .description("Builds an Eclipse project (including ABL via PDSOE builder)")
            .inputSchema(new McpSchema.JsonSchema(
                "object",
                Map.of(
                    "project", Map.of("type", "string"),
                    "full", Map.of("type", "boolean", "description", "true = full build, false = incremental")),
                List.of("project"),
                null, null, null))
            .build();

        return new AsyncToolSpecification(tool, (exchange, req) -> {
            String projectName = param(req.arguments(), "project");
            if (projectName == null || projectName.isBlank()) return Mono.just(error("project is required"));
            boolean fullBuild = Boolean.TRUE.equals(req.arguments().get("full"));
            IProject project;
            try {
                project = resolveProject(projectName);
            } catch (IllegalArgumentException e) {
                return Mono.just(error(e.getMessage()));
            }

            return Mono.create(sink -> {
                WorkspaceJob job = new WorkspaceJob("MCP Build: " + projectName) {
                    @Override
                    public IStatus runInWorkspace(IProgressMonitor monitor) {
                        try {
                            int kind = fullBuild
                                ? IncrementalProjectBuilder.FULL_BUILD
                                : IncrementalProjectBuilder.INCREMENTAL_BUILD;
                            project.build(kind, ABL_BUILDER_ID, null, monitor);
                            sink.success(result("OK\n\n" + collectMarkers(project)));
                        } catch (CoreException e) {
                            sink.success(error("Build error: " + describe(e)));
                        }
                        return Status.OK_STATUS;
                    }
                };
                job.setRule(ResourcesPlugin.getWorkspace().getRoot());
                job.schedule();
            });
        });
    }

    public AsyncToolSpecification getMarkersTool() {
        McpSchema.Tool tool = McpSchema.Tool.builder()
            .name("get_markers")
            .description("Returns all errors and warnings for a project")
            .inputSchema(new McpSchema.JsonSchema(
                "object",
                Map.of("project", Map.of("type", "string")),
                List.of("project"),
                null, null, null))
            .build();

        return new AsyncToolSpecification(tool, (exchange, req) -> {
            String projectName = param(req.arguments(), "project");
            if (projectName == null || projectName.isBlank()) return Mono.just(error("project is required"));
            IProject project;
            try {
                project = resolveProject(projectName);
            } catch (IllegalArgumentException e) {
                return Mono.just(error(e.getMessage()));
            }
            return Mono.just(result(collectMarkers(project)));
        });
    }

    public AsyncToolSpecification getConsoleOutputTool() {
        McpSchema.Tool tool = McpSchema.Tool.builder()
            .name("get_console_output")
            .description("Returns the text content of the last active Eclipse console (build output, run output, etc.)")
            .inputSchema(new McpSchema.JsonSchema("object", Map.of(), null, false, null, null))
            .build();

        return new AsyncToolSpecification(tool, (exchange, req) -> {
            McpSchema.CallToolResult[] holder = new McpSchema.CallToolResult[1];
            Display.getDefault().syncExec(() -> {
                try {
                    IConsoleManager cm = ConsolePlugin.getDefault().getConsoleManager();
                    IConsole[] consoles = cm.getConsoles();
                    if (consoles.length == 0) { holder[0] = result("No consoles found"); return; }
                    IConsole last = consoles[consoles.length - 1];
                    if (!(last instanceof MessageConsole mc)) { holder[0] = result("Console is not a MessageConsole"); return; }
                    IDocument doc = mc.getDocument();
                    holder[0] = result(doc == null ? "(empty)" : doc.get());
                } catch (Exception e) {
                    holder[0] = error(describe(e));
                }
            });
            return Mono.just(holder[0]);
        });
    }

    public AsyncToolSpecification getMarkersForFileTool() {
        McpSchema.Tool tool = McpSchema.Tool.builder()
            .name("get_markers_for_file")
            .description("Returns all problem markers (errors, warnings, info) for a specific file.")
            .inputSchema(new McpSchema.JsonSchema(
                "object",
                Map.of(
                    "project", Map.of("type", "string"),
                    "path", Map.of("type", "string", "description", "Relative path, e.g. src/main.p")
                ),
                List.of("project", "path"), null, null, null))
            .build();

        return new AsyncToolSpecification(tool, (exchange, req) -> {
            String projectName = param(req.arguments(), "project");
            if (projectName == null || projectName.isBlank()) return Mono.just(error("project is required"));
            String filePath = param(req.arguments(), "path");
            if (filePath == null || filePath.isBlank()) return Mono.just(error("path is required"));
            IFile file;
            try {
                file = resolveFile(projectName, filePath);
            } catch (IllegalArgumentException e) {
                return Mono.just(error(e.getMessage()));
            }
            return Mono.just(result(collectMarkers(file)));
        });
    }

    public AsyncToolSpecification buildFileTool() {
        McpSchema.Tool tool = McpSchema.Tool.builder()
            .name("build_file")
            .description("Recompiles a specific file (always, even if unchanged) via an incremental project build "
                + "and returns markers (errors/warnings) for that file only.")
            .inputSchema(new McpSchema.JsonSchema(
                "object",
                Map.of(
                    "project", Map.of("type", "string"),
                    "path", Map.of("type", "string", "description", "Project-relative file path, e.g. src/myproc.p")),
                List.of("project", "path"), null, null, null))
            .build();

        return new AsyncToolSpecification(tool, (exchange, req) -> {
            String projectName = param(req.arguments(), "project");
            if (projectName == null || projectName.isBlank()) return Mono.just(error("project is required"));
            String filePath = param(req.arguments(), "path");
            if (filePath == null || filePath.isBlank()) return Mono.just(error("path is required"));

            IFile file;
            try {
                file = resolveFile(projectName, filePath);
            } catch (IllegalArgumentException e) {
                return Mono.just(error(e.getMessage()));
            }
            IProject project = file.getProject();

            Mono<McpSchema.CallToolResult> build = Mono.create(sink -> {
                long[] builtAt = new long[1];
                Exception[] failure = new Exception[1];
                WorkspaceJob job = new WorkspaceJob("MCP build_file") {
                    @Override
                    public IStatus runInWorkspace(IProgressMonitor monitor) {
                        try {
                            builtAt[0] = System.currentTimeMillis();
                            // Force a real recompile. IFile.touch() alone only bumps Eclipse's
                            // modification stamp: the file lands in the build delta, but the ABL
                            // builder compares the source's on-disk mtime against its .r and skips
                            // a source older than its r-code - even when a super class changed, so
                            // the .r went stale and build_file still reported OK (BUG-022, also the
                            // stale markers of BUG-014/BUG-018). Bump the disk mtime, refresh so
                            // Eclipse sees it, then touch to be sure the file is in the delta.
                            if (file.getLocation() != null) {
                                Files.setLastModifiedTime(file.getLocation().toFile().toPath(),
                                    FileTime.fromMillis(System.currentTimeMillis()));
                                file.refreshLocal(IResource.DEPTH_ZERO, monitor);
                            }
                            file.touch(monitor);
                            project.build(IncrementalProjectBuilder.INCREMENTAL_BUILD, ABL_BUILDER_ID, null, monitor);
                        } catch (CoreException | IOException e) {
                            failure[0] = e;
                        }
                        return Status.OK_STATUS;
                    }
                };
                job.setRule(ResourcesPlugin.getWorkspace().getRoot());
                // Read the markers only once the job is done, not inside it: a WorkspaceJob batches
                // resource-change events until it ends and holds the root rule, so a linter cannot
                // refresh its markers before that (BUG-018).
                job.addJobChangeListener(new JobChangeAdapter() {
                    @Override
                    public void done(IJobChangeEvent event) {
                        if (failure[0] != null) {
                            sink.success(error("Build error: " + describe(failure[0])));
                        } else if (!event.getResult().isOK()) {
                            sink.success(error("Build error: " + event.getResult().getMessage()));
                        } else {
                            // Waits, so keep it off the job worker thread.
                            Schedulers.boundedElastic().schedule(
                                () -> sink.success(result("OK\n\n" + settledMarkers(file, builtAt[0]))));
                        }
                    }
                });
                job.schedule();
            });
            return build;
        });
    }

    /** Longest time build_file waits for linters to replace markers that predate the build. */
    private static final long MARKER_SETTLE_MS = 2_000;

    /**
     * The file's markers after a build started at {@code builtAt}. While any marker predates the
     * build, gives asynchronous linters up to {@link #MARKER_SETTLE_MS} to refresh it; those still
     * left are flagged in the output. Returns at once when there are none.
     */
    private static String settledMarkers(IFile file, long builtAt) {
        long deadline = System.currentTimeMillis() + MARKER_SETTLE_MS;
        try {
            while (hasMarkerOlderThan(file, builtAt) && System.currentTimeMillis() < deadline) {
                Thread.sleep(100);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        String markers = collectMarkers(file, builtAt);
        return markers.isBlank() ? "No problems found." : markers;
    }

    private static boolean hasMarkerOlderThan(IFile file, long time) {
        try {
            for (IMarker m : file.findMarkers(IMarker.PROBLEM, true, IResource.DEPTH_ZERO)) {
                if (m.getCreationTime() < time) return true;
            }
            return false;
        } catch (CoreException e) {
            return file.exists(); // a marker vanished mid-read: look again
        }
    }

    public AsyncToolSpecification cleanProjectTool() {
        McpSchema.Tool tool = McpSchema.Tool.builder()
            .name("clean_project")
            .description("Cleans a project (removes derived build output) and triggers a full rebuild.")
            .inputSchema(new McpSchema.JsonSchema(
                "object",
                Map.of("project", Map.of("type", "string")),
                List.of("project"), null, null, null))
            .build();

        return new AsyncToolSpecification(tool, (exchange, req) -> {
            String projectName = param(req.arguments(), "project");
            if (projectName == null || projectName.isBlank()) return Mono.just(error("project is required"));
            IProject project;
            try {
                project = resolveProject(projectName);
            } catch (IllegalArgumentException e) {
                return Mono.just(error(e.getMessage()));
            }

            return Mono.create(sink -> {
                WorkspaceJob job = new WorkspaceJob("MCP clean_project: " + projectName) {
                    @Override
                    public IStatus runInWorkspace(IProgressMonitor monitor) {
                        try {
                            project.build(IncrementalProjectBuilder.CLEAN_BUILD, monitor);
                            sink.success(result("Cleaned " + projectName + ". Markers after clean:\n" + collectMarkers(project)));
                        } catch (CoreException e) {
                            sink.success(error(describe(e)));
                        }
                        return Status.OK_STATUS;
                    }
                };
                // CLEAN_BUILD triggers the ABL builder, which acquires the workspace-root
                // rule (R/); a narrower project rule (P/<project>) cannot nest inside it.
                job.setRule(ResourcesPlugin.getWorkspace().getRoot());
                job.schedule();
            });
        });
    }

    public AsyncToolSpecification rebuildFilesWithErrorsTool() {
        McpSchema.Tool tool = McpSchema.Tool.builder()
            .name("rebuild_files_with_errors")
            .description("Recompiles every file in the project that currently has an error marker, by "
                + "triggering PDSOE's own 'Recompile Files that Have Errors' command (the project-scoped "
                + "OpenEdge action). The recompile runs as a background build job, so call get_markers "
                + "afterwards to see the result.")
            .inputSchema(new McpSchema.JsonSchema(
                "object",
                Map.of(
                    "project", Map.of("type", "string"),
                    "command_id", Map.of("type", "string", "description",
                        "Optional override for the OpenEdge command id "
                            + "(default: com.openedge.pdt.text.compilefileswitherror)")),
                List.of("project"), null, null, null))
            .build();

        return new AsyncToolSpecification(tool, (exchange, req) -> {
            String projectName = param(req.arguments(), "project");
            if (projectName == null || projectName.isBlank()) return Mono.just(error("project is required"));
            IProject project;
            try {
                project = resolveProject(projectName);
            } catch (IllegalArgumentException e) {
                return Mono.just(error(e.getMessage()));
            }
            String override = param(req.arguments(), "command_id");
            String commandId = (override == null || override.isBlank())
                ? "com.openedge.pdt.text.compilefileswitherror"
                : override;

            McpSchema.CallToolResult[] holder = new McpSchema.CallToolResult[1];
            Display.getDefault().syncExec(() -> {
                try {
                    IWorkbench wb = PlatformUI.getWorkbench();
                    ICommandService commandService = wb.getService(ICommandService.class);
                    IHandlerService handlerService = wb.getService(IHandlerService.class);
                    if (commandService == null || handlerService == null) {
                        holder[0] = error("Workbench command services are unavailable");
                        return;
                    }
                    Command command = commandService.getCommand(commandId);
                    if (!command.isDefined()) {
                        holder[0] = error("Command not found: " + commandId
                            + " (the OpenEdge PDT text plugin must be installed - is this PDSOE?)");
                        return;
                    }
                    // The OpenEdge handler recompiles the error files of the selected resource(s);
                    // its menu visibleWhen requires a selection that iterates IResource. Supply the
                    // project as the active selection so the command targets exactly that project.
                    IStructuredSelection selection = new StructuredSelection(project);
                    IEvaluationContext context =
                        new EvaluationContext(handlerService.createContextSnapshot(true), selection);
                    context.addVariable(ISources.ACTIVE_CURRENT_SELECTION_NAME, selection);
                    context.setAllowPluginActivation(true);

                    ParameterizedCommand pc = new ParameterizedCommand(command, null);
                    handlerService.executeCommandInContext(pc, null, context);
                    holder[0] = result("Triggered '" + command.getName() + "' (" + commandId
                        + ") for project " + project.getName()
                        + ". The recompile runs as a background build job; call get_markers to see the result.");
                } catch (Exception e) {
                    holder[0] = error("Failed to run command " + commandId + ": " + describe(e));
                }
            });
            return Mono.just(holder[0]);
        });
    }
}
