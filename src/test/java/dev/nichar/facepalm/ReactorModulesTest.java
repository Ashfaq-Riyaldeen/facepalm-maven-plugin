/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Nikolas Charalambidis
 */

package dev.nichar.facepalm;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.apache.maven.execution.DefaultMavenExecutionRequest;
import org.apache.maven.execution.DefaultMavenExecutionResult;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Model;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.plugin.descriptor.PluginDescriptor;
import org.apache.maven.plugin.logging.SystemStreamLog;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.eclipse.aether.DefaultRepositorySystemSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ReactorModulesTest {
    @TempDir
    Path root;

    private final PluginDescriptor descriptor = descriptor();
    private final List<String> warnings = new ArrayList<>();
    private final SystemStreamLog log = new SystemStreamLog() {
        @Override
        public void warn(final CharSequence message) {
            warnings.add(message.toString());
        }
    };

    @Test
    void only_enabled_descendant_reactor_scans_are_excluded() {
        final var parent = project(root, null);
        final var child = project(root.resolve("child"), "false");
        final var skipped = project(root.resolve("skipped"), "true");
        final var nested = project(root.resolve("child/nested"), null);
        final var outside = project(root.resolveSibling("outside"), null);
        final var unbound = project(root.resolve("unbound"), null);
        unbound.getBuildPlugins().get(0).getExecutions().clear();
        final var session = session(parent, child, skipped, nested, outside, unbound);
        assertThat(exclusions(session, true, false)).containsExactlyInAnyOrder(root.resolve("child"), root.resolve(
            "child/nested"));
        session.setProjects(List.of(parent));
        assertThat(exclusions(session, true, false)).isEmpty();
    }

    @Test
    void execution_configuration_and_child_properties_override_plugin_configuration() {
        final var child = project(root.resolve("child"), "true");
        child.getProperties().setProperty("scan.disabled", "false");
        child.getBuildPlugins().get(0).getExecutions().get(0).setConfiguration(configuration("${scan.disabled}"));
        final var session = session(child);
        assertThat(exclusions(session, true, false)).containsExactly(root.resolve("child"));
        assertThat(session.getCurrentProject()).isSameAs(child);
        child.getProperties().setProperty("scan.disabled", "true");
        assertThat(exclusions(session, true, false)).isEmpty();
        child.getBuildPlugins().get(0).getExecutions().get(0).setConfiguration(configuration("${missing}"));
        assertThat(exclusions(session, true, false)).isEmpty();
    }

    @Test
    void user_property_and_disabled_bindings_are_respected() {
        final var child = project(root.resolve("child"), null);
        final var session = session(child);
        session.getUserProperties().setProperty("facepalm.skip", "true");
        assertThat(exclusions(session, true, false)).isEmpty();
        session.getUserProperties().setProperty("facepalm.skip", "false");
        assertThat(exclusions(session, true, false)).hasSize(1);
        child.getBuildPlugins().get(0).getExecutions().get(0).setPhase("none");
        assertThat(exclusions(session, true, false)).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({
        "validate,validate,true", "verify,validate,false", "verify,test,false", "verify,verify,true",
        "verify,install,true", "pre-clean,clean,true", "post-clean,clean,false", "verify,clean,false",
        "pre-site,site,true", "post-site,site,false", "site,verify,false", "none,verify,false",
        "custom,verify,false", "verify,custom,false", "verify,facepalm:scan,false" })
    void only_scans_reached_by_the_requested_lifecycle_are_delegated(final String phase,
                                                                     final String goal,
                                                                     final boolean delegated) {
        final var child = project(root.resolve("child"), null);
        child.getBuildPlugins().get(0).getExecutions().get(0).setPhase(phase);
        final var session = session(child);
        session.getRequest().setGoals(List.of(goal));
        assertThat(exclusions(session, true, false)).hasSize(delegated ? 1 : 0);
    }

    @Test
    void implicit_scan_phase_is_verify_and_each_requested_lifecycle_counts() {
        final var session = session(project(root.resolve("child"), null));
        session.getRequest().setGoals(List.of("clean", "test"));
        assertThat(exclusions(session, true, false)).isEmpty();
        session.getRequest().setGoals(List.of("clean", "verify"));
        assertThat(exclusions(session, true, false)).containsExactly(root.resolve("child"));
    }

    @Test
    void missing_requested_goals_preserve_parent_coverage() {
        final var session = session(project(root.resolve("child"), null));
        session.getRequest().setGoals(List.of());
        assertThat(exclusions(session, true, false)).isEmpty();
        session.getRequest().setGoals(null);
        assertThat(exclusions(session, true, false)).isEmpty();
    }

    @Test
    void legacy_modes_and_explicit_root_preserve_parent_coverage() {
        final var session = session(project(root, null), project(root.resolve("child"), null));
        assertThat(exclusions(session, false, false)).isEmpty();
        assertThat(warnings).isEmpty();
        assertThat(exclusions(session, true, true)).isEmpty();
        assertThat(exclusions(session, null, true)).isEmpty();
        assertThat(warnings).isEmpty();
        assertThat(exclusions(session, null, false)).isEmpty();
        exclusions(session.clone(), null, false);
        assertThat(warnings).hasSize(1);
        exclusions(session(project(root, null), project(root.resolve("child"), null)), null, false);
        assertThat(warnings).hasSize(2);
    }

    @Test
    void migration_hint_counts_bound_scans_when_a_direct_goal_is_requested() {
        final var session = session(project(root, null), project(root.resolve("child"), null));
        session.getRequest().setGoals(List.of("facepalm:scan"));
        assertThat(exclusions(session, null, false)).isEmpty();
        exclusions(session.clone(), null, false);
        assertThat(warnings).hasSize(1);
        assertThat(exclusions(session, true, false)).isEmpty();
        assertThat(exclusions(session, false, false)).isEmpty();
        assertThat(warnings).hasSize(1);
    }

    @Test
    void absent_session_is_harmless_and_single_scan_needs_no_hint() {
        assertThat(exclusions(null, true, false)).isEmpty();
        exclusions(session(project(root, null)), null, false);
        assertThat(warnings).isEmpty();
    }

    @Test
    void multiple_executions_need_only_one_enabled_scan() {
        final var child = project(root.resolve("child"), "true");
        final var plugin = child.getBuildPlugins().get(0);
        final var second = new PluginExecution();
        second.addGoal("scan");
        second.setPhase("verify");
        second.setConfiguration(configuration("false"));
        plugin.addExecution(second);
        assertThat(exclusions(session(child), true, false)).hasSize(1);
        second.getGoals().clear();
        second.addGoal("report");
        assertThat(exclusions(session(child), true, false)).isEmpty();
    }

    @Test
    void missing_plugin_and_missing_basedir_stay_with_parent() {
        final var unrelated = project(root.resolve("unrelated"), null);
        unrelated.getBuildPlugins().get(0).setArtifactId("other-plugin");
        final var noDirectory = project(root.resolve("missing"), null);
        noDirectory.setFile(null);
        assertThat(exclusions(session(unrelated, noDirectory), true, false)).isEmpty();
    }

    @Test
    void parallel_scans_emit_one_hint() {
        final var session = session(project(root, null), project(root.resolve("child"), null));
        java.util.stream.IntStream.range(0, 20).parallel()
            .forEach(index -> exclusions(session.clone(), null, false));
        assertThat(warnings).hasSize(1);
    }

    private java.util.Set<Path> exclusions(final MavenSession session,
                                           final Boolean enabled,
                                           final boolean explicitRoot) {
        return ReactorModules.exclusions(session, descriptor, root, enabled, explicitRoot, log);
    }

    private static PluginDescriptor descriptor() {
        final var descriptor = new PluginDescriptor();
        descriptor.setGroupId("dev.nichar");
        descriptor.setArtifactId("facepalm-maven-plugin");
        return descriptor;
    }

    private static MavenSession session(final MavenProject... projects) {
        final var request = new DefaultMavenExecutionRequest();
        request.setGoals(List.of("verify"));
        final var session = new MavenSession(null, new DefaultRepositorySystemSession(), request,
            new DefaultMavenExecutionResult());
        session.setProjects(List.of(projects));
        session.setCurrentProject(projects[0]);
        return session;
    }

    private static MavenProject project(final Path directory, final String skip) {
        final var model = new Model();
        model.setBuild(new org.apache.maven.model.Build());
        final var project = new MavenProject(model);
        project.setFile(directory.resolve("pom.xml").toFile());
        final var plugin = new Plugin();
        plugin.setGroupId("dev.nichar");
        plugin.setArtifactId("facepalm-maven-plugin");
        plugin.setConfiguration(configuration(skip));
        final var execution = new PluginExecution();
        execution.addGoal("scan");
        plugin.addExecution(execution);
        project.getBuild().addPlugin(plugin);
        return project;
    }

    private static Xpp3Dom configuration(final String skip) {
        final var configuration = new Xpp3Dom("configuration");
        if (skip != null) {
            final var value = new Xpp3Dom("skip");
            value.setValue(skip);
            configuration.addChild(value);
        }
        return configuration;
    }
}
