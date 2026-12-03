/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Nikolas Charalambidis
 */

package dev.nichar.facepalm;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.PluginParameterExpressionEvaluator;
import org.apache.maven.plugin.descriptor.PluginDescriptor;
import org.apache.maven.plugin.logging.Log;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.component.configurator.expression.ExpressionEvaluationException;
import org.codehaus.plexus.util.xml.Xpp3Dom;

/** Maven-only discovery of modules that take responsibility for their own scans. */
final class ReactorModules {

    /** Build-scoped marker shared by parallel Maven sessions and plugin class loaders. */
    private static final String HINT_KEY = "dev.nichar.facepalm.reactorHint";

    /** Migration advice required while the legacy default remains in effect. */
    private static final String HINT = "Child modules are scanned again by the parent. Set "
        + "skipReactorModules=true to scan each file once. In 2.0.0 this is the default.";

    /** Ordered standard lifecycles; requesting a phase runs only its own lifecycle through that phase. */
    private static final List<List<String>> LIFECYCLES = List.of(
        List.of("validate", "initialize", "generate-sources", "process-sources", "generate-resources",
            "process-resources", "compile", "process-classes", "generate-test-sources", "process-test-sources",
            "generate-test-resources", "process-test-resources", "test-compile", "process-test-classes", "test",
            "prepare-package", "package", "pre-integration-test", "integration-test", "post-integration-test",
            "verify", "install", "deploy"),
        List.of("pre-clean", "clean", "post-clean"),
        List.of("pre-site", "site", "post-site", "site-deploy"));

    private ReactorModules() {
    }

    static Set<Path> exclusions(final MavenSession session,
                                final PluginDescriptor descriptor,
                                final MojoExecution invocation,
                                final Path root,
                                final Boolean enabled,
                                final boolean explicitRoot,
                                final Log log) {
        if (explicitRoot) {
            if (enabled != null) {
                log.debug("Ignoring skipReactorModules because root is explicitly configured.");
            }
            return Set.of();
        }
        if (session == null || session.getProjects() == null || Boolean.FALSE.equals(enabled)) {
            return Set.of();
        }
        if (enabled == null && Boolean.TRUE.equals(session.getRepositorySession().getData().get(HINT_KEY))) {
            return Set.of();
        }
        final var scanning = session.getProjects().stream()
            .filter(project -> scans(session, descriptor, invocation, project, root));
        if (enabled == null) {
            if (scanning.findAny().isPresent()
                && session.getRepositorySession().getData().set(HINT_KEY, null, Boolean.TRUE)) {
                log.warn(HINT);
            }
            return Set.of();
        }
        final var excluded = scanning.map(project -> project.getBasedir().toPath().toAbsolutePath()
            .normalize())
            .collect(Collectors.toUnmodifiableSet());
        log.debug("Excluded reactor module directories: " + excluded.stream().sorted().toList());
        return excluded;
    }

    private static boolean scans(final MavenSession session,
                                 final PluginDescriptor descriptor,
                                 final MojoExecution invocation,
                                 final MavenProject project,
                                 final Path root) {
        if (project.getBasedir() == null) {
            return false;
        }
        final var directory = project.getBasedir().toPath().toAbsolutePath().normalize();
        if (directory.equals(root) || !directory.startsWith(root)) {
            return false;
        }
        final var key = descriptor.getGroupId() + ":" + descriptor.getArtifactId();
        final var plugin = project.getPlugin(key);
        final var childSession = session.clone();
        childSession.setCurrentProject(project);
        if (invocation != null && invocation.getSource() == MojoExecution.Source.CLI) {
            final var executionId = invocation.getExecutionId();
            if (executionId == null) {
                return false;
            }
            // Maven also configures direct goals from plugin management.
            final var cliPlugin = plugin == null && project.getPluginManagement() != null
                ? project.getPluginManagement().getPluginsAsMap().get(key)
                : plugin;
            final var execution = cliPlugin == null ? null
                : cliPlugin.getExecutions().stream()
                    .filter(candidate -> executionId.equals(candidate.getId())).findFirst().orElse(null);
            final var candidate = new MojoExecution(descriptor.getMojo("scan"), executionId,
                MojoExecution.Source.CLI);
            return enabled(childSession, candidate, configuration(cliPlugin, execution));
        }
        if (plugin == null) {
            return false;
        }
        for (final var execution : plugin.getExecutions()) {
            final var phase = execution.getPhase() == null ? descriptor.getMojo("scan").getPhase()
                : execution.getPhase();
            if (!execution.getGoals().contains("scan") || !reaches(session, phase)) {
                continue;
            }
            final var candidate = new MojoExecution(descriptor.getMojo("scan"), execution.getId(),
                MojoExecution.Source.LIFECYCLE);
            if (enabled(childSession, candidate, configuration(plugin, execution))) {
                return true;
            }
        }
        return false;
    }

    private static Xpp3Dom configuration(final Plugin plugin, final PluginExecution execution) {
        return Xpp3Dom.mergeXpp3Dom(
            execution == null || execution.getConfiguration() == null ? new Xpp3Dom("configuration")
                : new Xpp3Dom((Xpp3Dom) execution.getConfiguration()),
            plugin == null ? null : (Xpp3Dom) plugin.getConfiguration());
    }

    private static boolean enabled(final MavenSession session,
                                   final MojoExecution execution,
                                   final Xpp3Dom configuration) {
        if (configuration.getChild("root") != null) {
            // The child scans only its own root, so the parent keeps its directory.
            return false;
        }
        execution.setConfiguration(configuration);
        final var evaluator = new PluginParameterExpressionEvaluator(session, execution);
        final var skip = configuration.getChild("skip");
        try {
            if (evaluator.evaluate("${root}") != null) {
                return false;
            }
            final var resolved = evaluator.evaluate(skip == null || skip.getValue() == null
                ? "${facepalm.skip}"
                : skip.getValue());
            // Unresolved expressions must not cause a silent coverage loss.
            return resolved == null && (skip == null || skip.getValue() == null)
                || resolved != null && "false".equalsIgnoreCase(resolved.toString().trim());
        } catch (ExpressionEvaluationException e) {
            // Keep the parent scanning if the child's configuration cannot be evaluated.
            return false;
        }
    }

    private static boolean reaches(final MavenSession session, final String phase) {
        final var goals = session.getGoals();
        if (goals == null || phase == null) {
            return false;
        }
        for (final var lifecycle : LIFECYCLES) {
            final var index = lifecycle.indexOf(phase);
            if (index >= 0 && goals.stream().anyMatch(goal -> lifecycle.indexOf(goal) >= index)) {
                return true;
            }
        }
        // Unknown tasks or phases cannot establish that another scan will cover the child's files.
        return false;
    }
}
