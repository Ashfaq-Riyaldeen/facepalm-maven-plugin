/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Nikolas Charalambidis
 */

package dev.nichar.facepalm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.IntStream;
import org.apache.maven.execution.DefaultMavenExecutionRequest;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Build;
import org.apache.maven.model.Model;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.model.PluginManagement;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.descriptor.MojoDescriptor;
import org.apache.maven.plugin.descriptor.PluginDescriptor;
import org.apache.maven.plugin.logging.SystemStreamLog;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.eclipse.aether.DefaultRepositorySystemSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class ReactorModulesTest {
    @TempDir
    Path root;

    private final PluginDescriptor descriptor = descriptor();
    private final List<String> warnings = new CopyOnWriteArrayList<>();
    private final List<String> debug = new ArrayList<>();
    private final SystemStreamLog log = new SystemStreamLog() {
        @Override
        public void debug(final CharSequence message) {
            debug.add(message.toString());
        }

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
        "custom,verify,false", "verify,custom,false" })
    void only_scans_reached_by_the_requested_lifecycle_are_delegated(final String phase,
                                                                     final String goal,
                                                                     final boolean delegated) {
        final var child = project(root.resolve("child"), null);
        child.getBuildPlugins().get(0).getExecutions().get(0).setPhase(phase);
        final var session = session(child);
        session.getRequest().setGoals(List.of(goal));
        assertThat(exclusions(session, true, false)).hasSize(delegated ? 1 : 0);
        assertThat(exclusions(session, null, false)).isEmpty();
        assertThat(warnings).hasSize(delegated ? 1 : 0);
    }

    @Test
    void descriptor_phase_and_explicit_execution_phase_are_respected() {
        final var child = project(root.resolve("child"), null);
        final var execution = child.getBuildPlugins().get(0).getExecutions().get(0);
        final var session = session(child);
        descriptor.getMojo("scan").setPhase("test");
        session.getRequest().setGoals(List.of("clean", "compile"));
        assertThat(exclusions(session, true, false)).isEmpty();
        session.getRequest().setGoals(List.of("clean", "test"));
        assertThat(exclusions(session, true, false)).containsExactly(root.resolve("child"));
        execution.setPhase("verify");
        assertThat(exclusions(session, true, false)).isEmpty();
        session.getRequest().setGoals(List.of("clean", "verify"));
        assertThat(exclusions(session, true, false)).containsExactly(root.resolve("child"));
        execution.setPhase(null);
        descriptor.getMojo("scan").setPhase(null);
        assertThat(exclusions(session, true, false)).isEmpty();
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
        assertThat(debug).hasSize(1);
        assertThat(exclusions(session, null, true)).isEmpty();
        assertThat(debug).hasSize(1);
        assertThat(warnings).isEmpty();
        assertThat(exclusions(session, null, false)).isEmpty();
        exclusions(session.clone(), null, false);
        assertThat(warnings).hasSize(1);
        exclusions(session(project(root, null), project(root.resolve("child"), null)), null, false);
        assertThat(warnings).hasSize(2);
    }

    @Test
    void migration_hint_follows_direct_scans_without_lifecycle_bindings() {
        final var session = session(project(root, null), project(root.resolve("child"), null));
        session.getProjects().forEach(project -> project.getBuildPlugins().get(0).getExecutions().clear());
        session.getRequest().setGoals(List.of("facepalm:scan"));
        final var invocation = invocation("default-cli", MojoExecution.Source.CLI);
        assertThat(exclusions(session, invocation, null, false)).isEmpty();
        exclusions(session.clone(), invocation, null, false);
        assertThat(warnings).hasSize(1);
        assertThat(exclusions(session, invocation, true, false)).containsExactly(root.resolve("child"));
        assertThat(exclusions(session, invocation, false, false)).isEmpty();
        assertThat(warnings).hasSize(1);
    }

    @Test
    void sibling_scans_do_not_trigger_the_parent_migration_hint() {
        final var first = project(root.resolve("first"), null);
        final var second = project(root.resolve("second"), null);
        final var session = session(first, second);
        for (final var project : session.getProjects()) {
            session.setCurrentProject(project);
            assertThat(ReactorModules.exclusions(session, descriptor,
                invocation("scan", MojoExecution.Source.LIFECYCLE), project.getBasedir().toPath(), null, false,
                log)).isEmpty();
        }
        assertThat(warnings).isEmpty();
        verify(session, never()).clone();
    }

    @Test
    void migration_hint_stops_after_one_delegated_child_and_is_not_recomputed() {
        final var session = session(project(root, null), project(root.resolve("first"), null),
            project(root.resolve("second"), null));
        assertThat(exclusions(session, null, false)).isEmpty();
        verify(session, times(1)).clone();
        assertThat(exclusions(session, null, false)).isEmpty();
        verify(session, times(1)).clone();
        assertThat(warnings).hasSize(1);
    }

    @ParameterizedTest
    @CsvSource({
        "LIFECYCLE,false", "LIFECYCLE,true", "CLI,false", "CLI,true" })
    void child_with_an_explicit_root_stays_covered_by_parent(final MojoExecution.Source source,
                                                             final boolean executionRoot) {
        final var child = project(root.resolve("child"), null);
        final var plugin = child.getBuildPlugins().get(0);
        final var execution = plugin.getExecutions().get(0);
        execution.setId("default-cli");
        final var configuration = (Xpp3Dom) (executionRoot ? configuration(null) : plugin.getConfiguration());
        final var childRoot = new Xpp3Dom("root");
        childRoot.setValue("${project.basedir}/src");
        configuration.addChild(childRoot);
        if (executionRoot) {
            execution.setConfiguration(configuration);
        }
        final var session = session(project(root, null), child);
        session.getRequest().setGoals(List.of(source == MojoExecution.Source.CLI ? "facepalm:scan" : "verify"));
        final var invocation = invocation("default-cli", source);
        assertThat(exclusions(session, invocation, true, false)).isEmpty();
        assertThat(exclusions(session, invocation, null, false)).isEmpty();
        assertThat(warnings).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "LIFECYCLE", "CLI" })
    void child_root_property_stays_covered_by_parent(final MojoExecution.Source source) {
        final var child = project(root.resolve("child"), null);
        child.getProperties().setProperty("root", "${project.basedir}/src");
        final var session = session(project(root, null), child);
        session.getRequest().setGoals(List.of(source == MojoExecution.Source.CLI ? "facepalm:scan" : "verify"));
        final var invocation = invocation("default-cli", source);
        assertThat(exclusions(session, invocation, true, false)).isEmpty();
        assertThat(exclusions(session, invocation, null, false)).isEmpty();
        assertThat(warnings).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "facepalm:scan", "dev.nichar:facepalm-maven-plugin:scan",
        "dev.nichar:facepalm-maven-plugin:0.0.0-SNAPSHOT:scan", "facepalm:scan@selected" })
    void direct_scans_use_maven_invocation_metadata_instead_of_requested_phase_names(final String goal) {
        final var child = project(root.resolve("child"), null);
        final var session = session(child);
        session.getRequest().setGoals(List.of(goal));
        final var invocation = invocation(goal.endsWith("@selected") ? "selected" : "default-cli",
            MojoExecution.Source.CLI);
        assertThat(exclusions(session, invocation, true, false)).containsExactly(root.resolve("child"));
        assertThat(exclusions(session, invocation, true, true)).isEmpty();
    }

    @Test
    void direct_scans_do_not_need_a_plugin_declaration_or_lifecycle_binding() {
        final var unbound = project(root.resolve("unbound"), null);
        unbound.getBuildPlugins().get(0).getExecutions().clear();
        final var undeclared = project(root.resolve("undeclared"), null);
        undeclared.getBuild().getPlugins().clear();
        final var skipped = project(root.resolve("skipped"), "true");
        final var outside = project(root.resolveSibling("outside"), null);
        final var session = session(project(root, null), unbound, undeclared, skipped, outside);
        final var invocation = invocation("default-cli", MojoExecution.Source.CLI);
        assertThat(exclusions(session, invocation, true, false)).containsExactlyInAnyOrder(root.resolve("unbound"),
            root.resolve("undeclared"));
        session.setProjects(List.of(session.getCurrentProject()));
        assertThat(exclusions(session, invocation, true, false)).isEmpty();
    }

    @Test
    void direct_scan_skip_comes_from_the_selected_execution_not_a_lifecycle_binding() {
        final var child = project(root.resolve("child"), "true");
        final var plugin = child.getBuildPlugins().get(0);
        plugin.getExecutions().get(0).setConfiguration(configuration("false"));
        final var cli = new PluginExecution();
        cli.setId("default-cli");
        cli.setConfiguration(configuration("${scan.disabled}"));
        plugin.addExecution(cli);
        final var session = session(project(root, null), child);
        final var invocation = invocation("default-cli", MojoExecution.Source.CLI);
        child.getProperties().setProperty("scan.disabled", "true");
        assertThat(exclusions(session, invocation, true, false)).isEmpty();
        child.getProperties().setProperty("scan.disabled", "false");
        assertThat(exclusions(session, invocation, true, false)).containsExactly(root.resolve("child"));
        assertThat(session.getCurrentProject().getBasedir().toPath()).isEqualTo(root);
        cli.setConfiguration(configuration("${missing}"));
        assertThat(exclusions(session, invocation, true, false)).isEmpty();
        cli.setConfiguration(configuration("${project.nonexistent.value}"));
        assertThat(exclusions(session, invocation, true, false)).isEmpty();
        assertThat(((Xpp3Dom) plugin.getConfiguration()).getChild("skip").getValue()).isEqualTo("true");
    }

    @Test
    void managed_cli_configuration_resolves_skip_in_the_child_project() {
        final var child = managedProject(root.resolve("child"), "${secrets.skip}");
        final var session = session(project(root, null), child);
        session.getRequest().setGoals(List.of("facepalm:scan"));
        final var invocation = invocation("default-cli", MojoExecution.Source.CLI);
        child.getProperties().setProperty("secrets.skip", "true");
        assertThat(exclusions(session, invocation, true, false)).isEmpty();
        assertThat(exclusions(session, invocation, null, false)).isEmpty();
        assertThat(warnings).isEmpty();
        child.getProperties().setProperty("secrets.skip", "false");
        assertThat(exclusions(session, invocation, true, false)).containsExactly(root.resolve("child"));
        child.getProperties().remove("secrets.skip");
        assertThat(exclusions(session, invocation, true, false)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "default-cli", "selected" })
    void managed_cli_execution_overrides_plugin_configuration(final String id) {
        final var child = managedProject(root.resolve("child"), "false");
        final var execution = new PluginExecution();
        execution.setId(id);
        execution.setPhase("none");
        execution.setConfiguration(configuration("true"));
        child.getPluginManagement().getPlugins().get(0).addExecution(execution);
        final var session = session(child);
        final var invocation = invocation(id, MojoExecution.Source.CLI);
        assertThat(exclusions(session, invocation, true, false)).isEmpty();
        execution.setConfiguration(configuration("false"));
        assertThat(exclusions(session, invocation, true, false)).containsExactly(root.resolve("child"));
    }

    @Test
    void active_build_plugin_takes_precedence_over_managed_cli_configuration() {
        final var child = project(root.resolve("child"), "false");
        final var managed = managedProject(root.resolve("managed"), "true").getPluginManagement();
        child.getBuild().setPluginManagement(managed);
        final var session = session(child);
        final var invocation = invocation("default-cli", MojoExecution.Source.CLI);
        assertThat(exclusions(session, invocation, true, false)).containsExactly(root.resolve("child"));
        child.getBuildPlugins().get(0).setConfiguration(configuration("true"));
        managed.getPlugins().get(0).setConfiguration(configuration("false"));
        assertThat(exclusions(session, invocation, true, false)).isEmpty();
    }

    @Test
    void managed_executions_do_not_create_lifecycle_bindings() {
        final var session = session(project(root, null), managedProject(root.resolve("child"), "false"));
        assertThat(exclusions(session, true, false)).isEmpty();
        assertThat(exclusions(session, null, false)).isEmpty();
        assertThat(warnings).isEmpty();
    }

    @Test
    void named_direct_execution_can_be_configuration_only_and_disabled_for_the_lifecycle() {
        final var child = project(root.resolve("child"), "true");
        final var named = new PluginExecution();
        named.setId("selected");
        named.setPhase("none");
        named.setConfiguration(configuration("false"));
        child.getBuildPlugins().get(0).addExecution(named);
        final var session = session(child);
        assertThat(exclusions(session, invocation("default-cli", MojoExecution.Source.CLI), true, false)).isEmpty();
        assertThat(exclusions(session, invocation("selected", MojoExecution.Source.CLI), true, false))
            .containsExactly(root.resolve("child"));
        named.setConfiguration(configuration("true"));
        assertThat(exclusions(session, invocation("selected", MojoExecution.Source.CLI), true, false)).isEmpty();
    }

    @Test
    void direct_scan_respects_user_properties_and_retains_coverage_without_invocation_metadata() {
        final var session = session(project(root.resolve("child"), null));
        session.getRequest().setGoals(List.of("facepalm:scan"));
        final var invocation = invocation("default-cli", MojoExecution.Source.CLI);
        session.getUserProperties().setProperty("facepalm.skip", "true");
        assertThat(exclusions(session, invocation, true, false)).isEmpty();
        session.getUserProperties().setProperty("facepalm.skip", "false");
        assertThat(exclusions(session, invocation, true, false)).hasSize(1);
        assertThat(exclusions(session, null, true, false)).isEmpty();
        assertThat(exclusions(session, invocation("default-cli", null), true, false)).isEmpty();
        assertThat(exclusions(session, invocation(null, MojoExecution.Source.CLI), true, false)).isEmpty();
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
        IntStream.range(0, 20).parallel()
            .forEach(index -> exclusions(session.clone(), null, false));
        assertThat(warnings).hasSize(1);
    }

    private Set<Path> exclusions(final MavenSession session,
                                 final Boolean enabled,
                                 final boolean explicitRoot) {
        return exclusions(session, invocation("scan", MojoExecution.Source.LIFECYCLE), enabled, explicitRoot);
    }

    private Set<Path> exclusions(final MavenSession session,
                                 final MojoExecution invocation,
                                 final Boolean enabled,
                                 final boolean explicitRoot) {
        return ReactorModules.exclusions(session, descriptor, invocation, root, enabled, explicitRoot, log);
    }

    private MojoExecution invocation(final String id, final MojoExecution.Source source) {
        return new MojoExecution(descriptor.getMojo("scan"), id, source);
    }

    private static PluginDescriptor descriptor() {
        final var descriptor = new PluginDescriptor();
        descriptor.setGroupId("dev.nichar");
        descriptor.setArtifactId("facepalm-maven-plugin");
        final var mojo = new MojoDescriptor();
        mojo.setGoal("scan");
        mojo.setPhase("verify");
        mojo.setPluginDescriptor(descriptor);
        assertDoesNotThrow(() -> descriptor.addMojo(mojo));
        return descriptor;
    }

    private static MavenSession session(final MavenProject... projects) {
        final var request = new DefaultMavenExecutionRequest();
        request.setGoals(List.of("verify"));
        return session(request, new DefaultRepositorySystemSession(callback -> false), List.of(projects),
            projects[0]);
    }

    private static MavenSession session(final DefaultMavenExecutionRequest request,
                                        final DefaultRepositorySystemSession repository,
                                        final List<MavenProject> projects,
                                        final MavenProject currentProject) {
        final var session = mock(MavenSession.class, CALLS_REAL_METHODS);
        doReturn(request).when(session).getRequest();
        doReturn(repository).when(session).getRepositorySession();
        doReturn(request.getUserProperties()).when(session).getUserProperties();
        doReturn(request.getSystemProperties()).when(session).getSystemProperties();
        doAnswer(invocation -> request.getGoals()).when(session).getGoals();
        doAnswer(invocation -> session(request, repository, session.getProjects(), session.getCurrentProject()))
            .when(session).clone();
        session.setProjects(projects);
        session.setCurrentProject(currentProject);
        return session;
    }

    private static MavenProject project(final Path directory, final String skip) {
        final var model = new Model();
        model.setBuild(new Build());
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

    private static MavenProject managedProject(final Path directory, final String skip) {
        final var project = project(directory, skip);
        final var plugin = project.getBuild().getPlugins().remove(0);
        final var managed = new PluginManagement();
        managed.addPlugin(plugin);
        project.getBuild().setPluginManagement(managed);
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
