package org.hibernate.infra.bot.tests;

import static io.quarkiverse.githubapp.testing.GitHubAppTesting.given;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.hibernate.infra.bot.util.WorkflowJobAnnotations;
import org.hibernate.infra.bot.zulip.ZulipClient;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import io.quarkiverse.githubapp.testing.GitHubAppTest;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.vertx.core.json.JsonObject;
import org.eclipse.microprofile.rest.client.inject.RestClient;
import org.kohsuke.github.GHArtifact;
import org.kohsuke.github.GHEvent;
import org.kohsuke.github.GHRepository;
import org.kohsuke.github.GHWorkflowJob;
import org.kohsuke.github.GHWorkflowRun;
import org.kohsuke.github.GHWorkflowRunQueryBuilder;
import org.kohsuke.github.PagedIterable;
import org.kohsuke.github.PagedIterator;
import org.kohsuke.github.function.InputStreamFunction;
import org.mockito.Answers;

@QuarkusTest
@GitHubAppTest
public class NotifyZulipOnBuildFailureTest {

	private static final String REPO_NAME = "hibernate/hibernate-orm";

	@InjectMock
	@RestClient
	ZulipClient zulipClientMock;

	@InjectMock
	WorkflowJobAnnotations workflowJobAnnotationsMock;

	@ParameterizedTest
	@CsvSource({ "Bot, User, true", "User, Bot, false", ", Bot, false" })
	void dispatchFailure_usesOriginalActor(String actorType, String triggeringActorType, boolean notify) throws IOException {
		var payload = new JsonObject( workflowRunFailurePayload( "hibernate-orm", "Nightly", "workflow_dispatch" ) );
		var run = payload.getJsonObject( "workflow_run" );
		run.put( "head_branch", "8.0" );
		if ( actorType != null ) {
			run.put( "actor", new JsonObject().put( "type", actorType ) );
		}
		run.put( "triggering_actor", new JsonObject().put( "type", triggeringActorType ) );
		given()
				.github( mocks -> mocks.configFile( "hibernate-github-bot.yml" )
						.fromString( "features: [ NOTIFY_ZULIP_ON_BUILD_FAILURE ]" ) )
				.when()
				.payloadFromString( payload.encode() )
				.event( GHEvent.WORKFLOW_RUN )
				.then()
				.github( mocks -> {
					if ( notify ) {
						verify( zulipClientMock ).sendMessage( "stream", "hibernate-orm-dev", "GitHub workflow failures",
								"**[Nightly](https://github.com/hibernate/hibernate-orm/actions/runs/14112498346)** failed on `8.0` in hibernate/hibernate-orm." );
					}
					else {
						verifyNoInteractions( zulipClientMock );
					}
				} );
	}

	@ParameterizedTest
	@CsvSource({
			"hibernate/hibernate-orm, hibernate-orm-dev",
			"another-owner/hibernate-orm, hibernate-infra",
			", hibernate-infra"
	})
	void centralDeploymentFailure_routesByPublishingMetadata(String project, String channel) throws IOException {
		var payload = new JsonObject( workflowRunFailurePayload( ".github", "Publish request", "deployment_status" ) );
		payload.getJsonObject( "workflow_run" ).put( "path", ".github/workflows/publish-request-handler.yml" );
		given().github( mocks -> {
			var run = mocks.ghObject( GHWorkflowRun.class, 14112498346L );
			List<GHArtifact> artifacts = List.of();
			if ( project != null ) {
				var bytes = new ByteArrayOutputStream();
				try ( var zip = new ZipOutputStream( bytes ) ) {
					zip.putNextEntry( new ZipEntry( "publishing-request.json" ) );
					zip.write( new JsonObject().put( "repository", project ).encode().getBytes( StandardCharsets.UTF_8 ) );
				}
				var artifact = mock( GHArtifact.class );
				when( artifact.getName() ).thenReturn( "publishing-request-metadata" );
				when( artifact.download( any() ) ).thenAnswer( invocation -> invocation
						.<InputStreamFunction<String>>getArgument( 0 ).apply( new ByteArrayInputStream( bytes.toByteArray() ) ) );
				artifacts = List.of( artifact );
			}
			var page = PullRequestMockHelper.mockPagedIterable( artifacts );
			when( run.listArtifacts() ).thenReturn( page );
		} ).when()
				.payloadFromString( payload.encode() )
				.event( GHEvent.WORKFLOW_RUN )
				.then()
				.github( mocks -> verify( zulipClientMock ).sendMessage(
						eq( "stream" ), eq( channel ), eq( "GitHub workflow failures" ), any() ) );
	}

	@Test
	void scheduleFailure_notifiesZulip() throws IOException {
		given()
				.github( mocks -> {
					mocks.configFile( "hibernate-github-bot.yml" )
							.fromString( "features: [ NOTIFY_ZULIP_ON_BUILD_FAILURE ]" );
				} )
				.when()
				.payloadFromClasspath( "/workflow-run-completed-failure-schedule.json" )
				.event( GHEvent.WORKFLOW_RUN )
				.then()
				.github( mocks -> {
					verify( zulipClientMock ).sendMessage(
							"stream",
							"hibernate-orm-dev",
							"GitHub workflow failures",
							"**[Hibernate ORM CI](https://github.com/hibernate/hibernate-orm/actions/runs/14112498346)** failed on `main` in hibernate/hibernate-orm."
					);
				} );
	}

	@Test
	void scheduleFailure_customChannelAndTopic() throws IOException {
		given()
				.github( mocks -> {
					mocks.configFile( "hibernate-github-bot.yml" )
							.fromString( """
									features: [ NOTIFY_ZULIP_ON_BUILD_FAILURE ]
									zulipNotification:
									  channel: custom-channel
									  topic: custom topic
									""" );
				} )
				.when()
				.payloadFromClasspath( "/workflow-run-completed-failure-schedule.json" )
				.event( GHEvent.WORKFLOW_RUN )
				.then()
				.github( mocks -> {
					verify( zulipClientMock ).sendMessage(
							"stream",
							"custom-channel",
							"custom topic",
							"**[Hibernate ORM CI](https://github.com/hibernate/hibernate-orm/actions/runs/14112498346)** failed on `main` in hibernate/hibernate-orm."
					);
				} );
	}

	@Test
	void scheduleFailure_unknownRepo_defaultsToInfraChannel() throws IOException {
		given()
				.github( mocks -> {
					mocks.configFile( "hibernate-github-bot.yml" )
							.fromString( "features: [ NOTIFY_ZULIP_ON_BUILD_FAILURE ]" );
				} )
				.when()
				.payloadFromString( """
						{
						  "action": "completed",
						  "workflow_run": {
						    "id": 14112498346,
						    "name": "Some CI",
						    "head_branch": "main",
						    "head_sha": "ddbf12d7d8ff89a85c579c98c75358d8e9015cc5",
						    "event": "schedule",
						    "status": "completed",
						    "conclusion": "failure",
						    "workflow_id": 124546728,
						    "url": "https://api.github.com/repos/hibernate/hibernate-tools/actions/runs/14112498346",
						    "html_url": "https://github.com/hibernate/hibernate-tools/actions/runs/14112498346",
						    "pull_requests": [],
						    "created_at": "2025-03-27T17:05:01Z",
						    "updated_at": "2025-03-27T17:19:44Z",
						    "run_attempt": 1,
						    "run_started_at": "2025-03-27T17:17:28Z",
						    "jobs_url": "https://api.github.com/repos/hibernate/hibernate-tools/actions/runs/14112498346/jobs",
						    "logs_url": "https://api.github.com/repos/hibernate/hibernate-tools/actions/runs/14112498346/logs",
						    "check_suite_url": "https://api.github.com/repos/hibernate/hibernate-tools/check-suites/36324304144",
						    "artifacts_url": "https://api.github.com/repos/hibernate/hibernate-tools/actions/runs/14112498346/artifacts",
						    "cancel_url": "https://api.github.com/repos/hibernate/hibernate-tools/actions/runs/14112498346/cancel",
						    "rerun_url": "https://api.github.com/repos/hibernate/hibernate-tools/actions/runs/14112498346/rerun",
						    "workflow_url": "https://api.github.com/repos/hibernate/hibernate-tools/actions/workflows/124546728",
						    "head_commit": {
						      "id": "ddbf12d7d8ff89a85c579c98c75358d8e9015cc5",
						      "message": "Some commit",
						      "timestamp": "2025-03-27T16:54:54Z",
						      "author": { "name": "Test", "email": "test@test.com" },
						      "committer": { "name": "Test", "email": "test@test.com" }
						    },
						    "repository": {
						      "id": 123456, "name": "hibernate-tools", "full_name": "hibernate/hibernate-tools",
						      "private": false, "owner": { "login": "hibernate", "id": 348262 },
						      "html_url": "https://github.com/hibernate/hibernate-tools"
						    },
						    "head_repository": {
						      "id": 123456, "name": "hibernate-tools", "full_name": "hibernate/hibernate-tools",
						      "private": false, "owner": { "login": "hibernate", "id": 348262 },
						      "html_url": "https://github.com/hibernate/hibernate-tools"
						    }
						  },
						  "workflow": {
						    "id": 124546728, "name": "Some CI",
						    "path": ".github/workflows/ci.yml", "state": "active"
						  },
						  "repository": {
						    "id": 123456, "name": "hibernate-tools", "full_name": "hibernate/hibernate-tools",
						    "private": false, "owner": { "login": "hibernate", "id": 348262 },
						    "html_url": "https://github.com/hibernate/hibernate-tools"
						  },
						  "installation": { "id": 15390286 }
						}
						""" )
				.event( GHEvent.WORKFLOW_RUN )
				.then()
				.github( mocks -> {
					verify( zulipClientMock ).sendMessage(
							"stream",
							"hibernate-infra",
							"GitHub workflow failures",
							"**[Some CI](https://github.com/hibernate/hibernate-tools/actions/runs/14112498346)** failed on `main` in hibernate/hibernate-tools."
					);
				} );
	}

	@Test
	void workflowRunFailure_resolvesTriggeringBranch() throws IOException {
		given()
				.github( mocks -> {
					mocks.configFile( "hibernate-github-bot.yml" )
							.fromString( "features: [ NOTIFY_ZULIP_ON_BUILD_FAILURE ]" );

					GHRepository repoMock = mocks.repository( REPO_NAME );
					mockTriggeringWorkflowRun( repoMock, "ddbf12d7d8ff89a85c579c98c75358d8e9015cc5",
							"6.6", GHEvent.PUSH );
				} )
				.when()
				.payloadFromClasspath( "/workflow-run-completed-failure-workflow-run.json" )
				.event( GHEvent.WORKFLOW_RUN )
				.then()
				.github( mocks -> {
					verify( zulipClientMock ).sendMessage(
							"stream",
							"hibernate-infra",
							"GitHub workflow failures",
							"**[GH Actions CI reporting](https://github.com/hibernate/hibernate-orm/actions/runs/14200000000)** failed on `6.6` in hibernate/hibernate-orm."
					);
				} );
	}

	@Test
	void featureDisabled_noNotification() throws IOException {
		given()
				.github( mocks -> {
					mocks.configFile( "hibernate-github-bot.yml" )
							.fromString( "features: [ CHECK_CONTRIBUTION_RULES ]" );
				} )
				.when()
				.payloadFromClasspath( "/workflow-run-completed-failure-schedule.json" )
				.event( GHEvent.WORKFLOW_RUN )
				.then()
				.github( mocks -> {
					verifyNoInteractions( zulipClientMock );
				} );
	}

	@Test
	void noConfig_defaultOnFeature_notifiesZulipWithDefaults() throws IOException {
		given()
				.github( mocks -> {
				} )
				.when()
				.payloadFromClasspath( "/workflow-run-completed-failure-schedule.json" )
				.event( GHEvent.WORKFLOW_RUN )
				.then()
				.github( mocks -> {
					verify( zulipClientMock ).sendMessage(
							"stream",
							"hibernate-orm-dev",
							"GitHub workflow failures",
							"**[Hibernate ORM CI](https://github.com/hibernate/hibernate-orm/actions/runs/14112498346)** failed on `main` in hibernate/hibernate-orm."
					);
				} );
	}

	@Test
	void successConclusion_noNotification() throws IOException {
		given()
				.github( mocks -> {
					mocks.configFile( "hibernate-github-bot.yml" )
							.fromString( "features: [ NOTIFY_ZULIP_ON_BUILD_FAILURE ]" );
				} )
				.when()
				.payloadFromClasspath( "/workflow-run-completed.json" )
				.event( GHEvent.WORKFLOW_RUN )
				.then()
				.github( mocks -> {
					verifyNoInteractions( zulipClientMock );
				} );
	}

	@Test
	void pullRequestEvent_noNotification() throws IOException {
		given()
				.github( mocks -> {
					mocks.configFile( "hibernate-github-bot.yml" )
							.fromString( "features: [ NOTIFY_ZULIP_ON_BUILD_FAILURE ]" );
				} )
				.when()
				.payloadFromString( """
						{
						  "action": "completed",
						  "workflow_run": {
						    "id": 14112498346,
						    "name": "Hibernate ORM CI",
						    "head_branch": "pr-branch",
						    "head_sha": "ddbf12d7d8ff89a85c579c98c75358d8e9015cc5",
						    "event": "pull_request",
						    "status": "completed",
						    "conclusion": "failure",
						    "workflow_id": 124546728,
						    "url": "https://api.github.com/repos/hibernate/hibernate-orm/actions/runs/14112498346",
						    "html_url": "https://github.com/hibernate/hibernate-orm/actions/runs/14112498346",
						    "pull_requests": [{"number": 42}],
						    "created_at": "2025-03-27T17:05:01Z",
						    "updated_at": "2025-03-27T17:19:44Z",
						    "run_attempt": 1,
						    "run_started_at": "2025-03-27T17:17:28Z",
						    "jobs_url": "https://api.github.com/repos/hibernate/hibernate-orm/actions/runs/14112498346/jobs",
						    "logs_url": "https://api.github.com/repos/hibernate/hibernate-orm/actions/runs/14112498346/logs",
						    "check_suite_url": "https://api.github.com/repos/hibernate/hibernate-orm/check-suites/36324304144",
						    "artifacts_url": "https://api.github.com/repos/hibernate/hibernate-orm/actions/runs/14112498346/artifacts",
						    "cancel_url": "https://api.github.com/repos/hibernate/hibernate-orm/actions/runs/14112498346/cancel",
						    "rerun_url": "https://api.github.com/repos/hibernate/hibernate-orm/actions/runs/14112498346/rerun",
						    "workflow_url": "https://api.github.com/repos/hibernate/hibernate-orm/actions/workflows/124546728",
						    "head_commit": {
						      "id": "ddbf12d7d8ff89a85c579c98c75358d8e9015cc5",
						      "message": "Some PR commit",
						      "timestamp": "2025-03-27T16:54:54Z",
						      "author": { "name": "Test", "email": "test@test.com" },
						      "committer": { "name": "Test", "email": "test@test.com" }
						    },
						    "repository": {
						      "id": 961036, "name": "hibernate-orm", "full_name": "hibernate/hibernate-orm",
						      "private": false, "owner": { "login": "hibernate", "id": 348262 },
						      "html_url": "https://github.com/hibernate/hibernate-orm"
						    },
						    "head_repository": {
						      "id": 961036, "name": "hibernate-orm", "full_name": "hibernate/hibernate-orm",
						      "private": false, "owner": { "login": "hibernate", "id": 348262 },
						      "html_url": "https://github.com/hibernate/hibernate-orm"
						    }
						  },
						  "workflow": {
						    "id": 124546728, "name": "Hibernate ORM CI",
						    "path": ".github/workflows/ci.yml", "state": "active"
						  },
						  "repository": {
						    "id": 961036, "name": "hibernate-orm", "full_name": "hibernate/hibernate-orm",
						    "private": false, "owner": { "login": "hibernate", "id": 348262 },
						    "html_url": "https://github.com/hibernate/hibernate-orm"
						  },
						  "installation": { "id": 15390286 }
						}
						""" )
				.event( GHEvent.WORKFLOW_RUN )
				.then()
				.github( mocks -> {
					verifyNoInteractions( zulipClientMock );
				} );
	}

	@Test
	void scheduleFailure_withFailingJobs_listsJobsInNotification() throws IOException {
		given()
				.github( mocks -> {
					mocks.configFile( "hibernate-github-bot.yml" )
							.fromString( "features: [ NOTIFY_ZULIP_ON_BUILD_FAILURE ]" );

					GHWorkflowRun workflowRunMock = mocks.ghObject( GHWorkflowRun.class, 14112498346L );
					mockFailingJobs( workflowRunMock,
							new JobInfo( "Build", "https://github.com/hibernate/hibernate-orm/actions/runs/14112498346/job/101",
									GHWorkflowRun.Conclusion.FAILURE ),
							new JobInfo( "Test - MySQL", "https://github.com/hibernate/hibernate-orm/actions/runs/14112498346/job/102",
									GHWorkflowRun.Conclusion.FAILURE ),
							new JobInfo( "Test - PostgreSQL", "https://github.com/hibernate/hibernate-orm/actions/runs/14112498346/job/103",
									GHWorkflowRun.Conclusion.SUCCESS )
					);
				} )
				.when()
				.payloadFromClasspath( "/workflow-run-completed-failure-schedule.json" )
				.event( GHEvent.WORKFLOW_RUN )
				.then()
				.github( mocks -> {
					verify( zulipClientMock ).sendMessage(
							"stream",
							"hibernate-orm-dev",
							"GitHub workflow failures",
							"**[Hibernate ORM CI](https://github.com/hibernate/hibernate-orm/actions/runs/14112498346)** failed on `main` in hibernate/hibernate-orm."
									+ "\nFailing jobs: **[Build](https://github.com/hibernate/hibernate-orm/actions/runs/14112498346/job/101)**, **[Test - MySQL](https://github.com/hibernate/hibernate-orm/actions/runs/14112498346/job/102)**"
					);
				} );
	}

	@Test
	void scheduleFailure_singleFailingJob_listsJobInNotification() throws IOException {
		given()
				.github( mocks -> {
					mocks.configFile( "hibernate-github-bot.yml" )
							.fromString( "features: [ NOTIFY_ZULIP_ON_BUILD_FAILURE ]" );

					GHWorkflowRun workflowRunMock = mocks.ghObject( GHWorkflowRun.class, 14112498346L );
					mockFailingJobs( workflowRunMock,
							new JobInfo( "Build", "https://github.com/hibernate/hibernate-orm/actions/runs/14112498346/job/101",
									GHWorkflowRun.Conclusion.FAILURE )
					);
				} )
				.when()
				.payloadFromClasspath( "/workflow-run-completed-failure-schedule.json" )
				.event( GHEvent.WORKFLOW_RUN )
				.then()
				.github( mocks -> {
					verify( zulipClientMock ).sendMessage(
							"stream",
							"hibernate-orm-dev",
							"GitHub workflow failures",
							"**[Hibernate ORM CI](https://github.com/hibernate/hibernate-orm/actions/runs/14112498346)** failed on `main` in hibernate/hibernate-orm."
									+ "\nFailing jobs: **[Build](https://github.com/hibernate/hibernate-orm/actions/runs/14112498346/job/101)**"
					);
				} );
	}

	@Test
	void scheduleFailure_noFailingJobs_noJobsListed() throws IOException {
		given()
				.github( mocks -> {
					mocks.configFile( "hibernate-github-bot.yml" )
							.fromString( "features: [ NOTIFY_ZULIP_ON_BUILD_FAILURE ]" );

					GHWorkflowRun workflowRunMock = mocks.ghObject( GHWorkflowRun.class, 14112498346L );
					mockFailingJobs( workflowRunMock );
				} )
				.when()
				.payloadFromClasspath( "/workflow-run-completed-failure-schedule.json" )
				.event( GHEvent.WORKFLOW_RUN )
				.then()
				.github( mocks -> {
					verify( zulipClientMock ).sendMessage(
							"stream",
							"hibernate-orm-dev",
							"GitHub workflow failures",
							"**[Hibernate ORM CI](https://github.com/hibernate/hibernate-orm/actions/runs/14112498346)** failed on `main` in hibernate/hibernate-orm."
					);
				} );
	}

	@Test
	void scheduleFailure_reusableWorkflowJobs_listsLeafJobsInNotification() throws IOException {
		given()
				.github( mocks -> {
					mocks.configFile( "hibernate-github-bot.yml" )
							.fromString( "features: [ NOTIFY_ZULIP_ON_BUILD_FAILURE ]" );

					GHWorkflowRun workflowRunMock = mocks.ghObject( GHWorkflowRun.class, 14112498346L );
					mockFailingJobs( workflowRunMock,
							new JobInfo( "Build / compile",
									"https://github.com/hibernate/hibernate-orm/actions/runs/14112498346/job/201",
									GHWorkflowRun.Conclusion.FAILURE ),
							new JobInfo( "Build / test",
									"https://github.com/hibernate/hibernate-orm/actions/runs/14112498346/job/202",
									GHWorkflowRun.Conclusion.SUCCESS ),
							new JobInfo( "Deploy / staging / verify",
									"https://github.com/hibernate/hibernate-orm/actions/runs/14112498346/job/203",
									GHWorkflowRun.Conclusion.FAILURE )
					);
				} )
				.when()
				.payloadFromClasspath( "/workflow-run-completed-failure-schedule.json" )
				.event( GHEvent.WORKFLOW_RUN )
				.then()
				.github( mocks -> {
					verify( zulipClientMock ).sendMessage(
							"stream",
							"hibernate-orm-dev",
							"GitHub workflow failures",
							"**[Hibernate ORM CI](https://github.com/hibernate/hibernate-orm/actions/runs/14112498346)** failed on `main` in hibernate/hibernate-orm."
									+ "\nFailing jobs: **[Build / compile](https://github.com/hibernate/hibernate-orm/actions/runs/14112498346/job/201)**, **[Deploy / staging / verify](https://github.com/hibernate/hibernate-orm/actions/runs/14112498346/job/203)**"
					);
				} );
	}

	@Test
	void ciReportingFailure_orm_notifiesInfraChannel() throws IOException {
		given()
				.github( mocks -> {
					mocks.configFile( "hibernate-github-bot.yml" )
							.fromString( "features: [ NOTIFY_ZULIP_ON_BUILD_FAILURE ]" );
				} )
				.when()
				.payloadFromString( workflowRunFailurePayload( "hibernate-orm", "CI Reporting", "workflow_run" ) )
				.event( GHEvent.WORKFLOW_RUN )
				.then()
				.github( mocks -> {
					verify( zulipClientMock ).sendMessage(
							"stream",
							"hibernate-infra",
							"GitHub workflow failures",
							"**[CI Reporting](https://github.com/hibernate/hibernate-orm/actions/runs/14112498346)** failed on `main` in hibernate/hibernate-orm."
					);
				} );
	}

	@Test
	void ciReportingFailure_search_notifiesInfraChannel() throws IOException {
		given()
				.github( mocks -> {
					mocks.configFile( "hibernate-github-bot.yml" )
							.fromString( "features: [ NOTIFY_ZULIP_ON_BUILD_FAILURE ]" );
				} )
				.when()
				.payloadFromString( workflowRunFailurePayload( "hibernate-search", "CI Reporting", "workflow_run" ) )
				.event( GHEvent.WORKFLOW_RUN )
				.then()
				.github( mocks -> {
					verify( zulipClientMock ).sendMessage(
							"stream",
							"hibernate-infra",
							"GitHub workflow failures",
							"**[CI Reporting](https://github.com/hibernate/hibernate-search/actions/runs/14112498346)** failed on `main` in hibernate/hibernate-search."
					);
				} );
	}

	@Test
	void ciReportingFailure_validator_notifiesInfraChannel() throws IOException {
		given()
				.github( mocks -> {
					mocks.configFile( "hibernate-github-bot.yml" )
							.fromString( "features: [ NOTIFY_ZULIP_ON_BUILD_FAILURE ]" );
				} )
				.when()
				.payloadFromString( workflowRunFailurePayload( "hibernate-validator", "CI Reporting", "workflow_run" ) )
				.event( GHEvent.WORKFLOW_RUN )
				.then()
				.github( mocks -> {
					verify( zulipClientMock ).sendMessage(
							"stream",
							"hibernate-infra",
							"GitHub workflow failures",
							"**[CI Reporting](https://github.com/hibernate/hibernate-validator/actions/runs/14112498346)** failed on `main` in hibernate/hibernate-validator."
					);
				} );
	}

	@Test
	void ciReportingFailure_reactive_notifiesInfraChannel() throws IOException {
		given()
				.github( mocks -> {
					mocks.configFile( "hibernate-github-bot.yml" )
							.fromString( "features: [ NOTIFY_ZULIP_ON_BUILD_FAILURE ]" );
				} )
				.when()
				.payloadFromString( workflowRunFailurePayload( "hibernate-reactive",
						"Hibernate Reactive CI reporting", "workflow_run" ) )
				.event( GHEvent.WORKFLOW_RUN )
				.then()
				.github( mocks -> {
					verify( zulipClientMock ).sendMessage(
							"stream",
							"hibernate-infra",
							"GitHub workflow failures",
							"**[Hibernate Reactive CI reporting](https://github.com/hibernate/hibernate-reactive/actions/runs/14112498346)** failed on `main` in hibernate/hibernate-reactive."
					);
				} );
	}

	@Test
	void ciReportingFailure_customChannelOverridesDefault() throws IOException {
		given()
				.github( mocks -> {
					mocks.configFile( "hibernate-github-bot.yml" )
							.fromString( """
									features: [ NOTIFY_ZULIP_ON_BUILD_FAILURE ]
									zulipNotification:
									  channel: custom-channel
									""" );
				} )
				.when()
				.payloadFromString( workflowRunFailurePayload( "hibernate-orm", "CI Reporting", "workflow_run" ) )
				.event( GHEvent.WORKFLOW_RUN )
				.then()
				.github( mocks -> {
					verify( zulipClientMock ).sendMessage(
							"stream",
							"custom-channel",
							"GitHub workflow failures",
							"**[CI Reporting](https://github.com/hibernate/hibernate-orm/actions/runs/14112498346)** failed on `main` in hibernate/hibernate-orm."
					);
				} );
	}

	@Test
	void nonReportingWorkflowFailure_notifiesRepoChannel() throws IOException {
		given()
				.github( mocks -> {
					mocks.configFile( "hibernate-github-bot.yml" )
							.fromString( "features: [ NOTIFY_ZULIP_ON_BUILD_FAILURE ]" );
				} )
				.when()
				.payloadFromString( workflowRunFailurePayload( "hibernate-search", "Hibernate Search CI", "schedule" ) )
				.event( GHEvent.WORKFLOW_RUN )
				.then()
				.github( mocks -> {
					verify( zulipClientMock ).sendMessage(
							"stream",
							"hibernate-search-dev",
							"GitHub workflow failures",
							"**[Hibernate Search CI](https://github.com/hibernate/hibernate-search/actions/runs/14112498346)** failed on `main` in hibernate/hibernate-search."
					);
				} );
	}

	@Test
	void scheduleFailure_withFailingJobAnnotations_surfacesFailureCause() throws IOException {
		given()
				.github( mocks -> {
					mocks.configFile( "hibernate-github-bot.yml" )
							.fromString( "features: [ NOTIFY_ZULIP_ON_BUILD_FAILURE ]" );

					GHWorkflowRun workflowRunMock = mocks.ghObject( GHWorkflowRun.class, 14112498346L );
					mockFailingJobs( workflowRunMock,
							new JobInfo( "Publish Develocity build scans",
									"https://github.com/hibernate/hibernate-orm/actions/runs/14112498346/job/101",
									GHWorkflowRun.Conclusion.FAILURE, 101L )
					);

					when( workflowJobAnnotationsMock.getAnnotations( any(), eq( 101L ) ) )
							.thenReturn( List.of(
									new WorkflowJobAnnotations.Annotation( "Failure cause",
											"2 Develocity build scan(s) failed to publish. This is likely a Develocity server issue, not a code problem." )
							) );
				} )
				.when()
				.payloadFromClasspath( "/workflow-run-completed-failure-schedule.json" )
				.event( GHEvent.WORKFLOW_RUN )
				.then()
				.github( mocks -> {
					verify( zulipClientMock ).sendMessage(
							"stream",
							"hibernate-orm-dev",
							"GitHub workflow failures",
							"**[Hibernate ORM CI](https://github.com/hibernate/hibernate-orm/actions/runs/14112498346)** failed on `main` in hibernate/hibernate-orm."
									+ "\nFailing jobs: **[Publish Develocity build scans](https://github.com/hibernate/hibernate-orm/actions/runs/14112498346/job/101)**"
									+ "\nFailure cause: 2 Develocity build scan(s) failed to publish. This is likely a Develocity server issue, not a code problem."
					);
				} );
	}

	@Test
	void scheduleFailure_withMultipleAnnotations_surfacesAll() throws IOException {
		given()
				.github( mocks -> {
					mocks.configFile( "hibernate-github-bot.yml" )
							.fromString( "features: [ NOTIFY_ZULIP_ON_BUILD_FAILURE ]" );

					GHWorkflowRun workflowRunMock = mocks.ghObject( GHWorkflowRun.class, 14112498346L );
					mockFailingJobs( workflowRunMock,
							new JobInfo( "Build",
									"https://github.com/hibernate/hibernate-orm/actions/runs/14112498346/job/101",
									GHWorkflowRun.Conclusion.FAILURE, 101L ),
							new JobInfo( "Publish",
									"https://github.com/hibernate/hibernate-orm/actions/runs/14112498346/job/102",
									GHWorkflowRun.Conclusion.FAILURE, 102L )
					);

					when( workflowJobAnnotationsMock.getAnnotations( any(), eq( 101L ) ) )
							.thenReturn( List.of() );
					when( workflowJobAnnotationsMock.getAnnotations( any(), eq( 102L ) ) )
							.thenReturn( List.of(
									new WorkflowJobAnnotations.Annotation( "Failure cause",
											"Server error during publish" )
							) );
				} )
				.when()
				.payloadFromClasspath( "/workflow-run-completed-failure-schedule.json" )
				.event( GHEvent.WORKFLOW_RUN )
				.then()
				.github( mocks -> {
					verify( zulipClientMock ).sendMessage(
							"stream",
							"hibernate-orm-dev",
							"GitHub workflow failures",
							"**[Hibernate ORM CI](https://github.com/hibernate/hibernate-orm/actions/runs/14112498346)** failed on `main` in hibernate/hibernate-orm."
									+ "\nFailing jobs: **[Build](https://github.com/hibernate/hibernate-orm/actions/runs/14112498346/job/101)**, **[Publish](https://github.com/hibernate/hibernate-orm/actions/runs/14112498346/job/102)**"
									+ "\nFailure cause: Server error during publish"
					);
				} );
	}

	@Test
	void failingJob_warningLevelAnnotation_notSurfaced() throws IOException {
		given()
				.github( mocks -> {
					mocks.configFile( "hibernate-github-bot.yml" )
							.fromString( "features: [ NOTIFY_ZULIP_ON_BUILD_FAILURE ]" );

					GHWorkflowRun workflowRunMock = mocks.ghObject( GHWorkflowRun.class, 14112498346L );
					mockFailingJobs( workflowRunMock,
							new JobInfo( "Build",
									"https://github.com/hibernate/hibernate-orm/actions/runs/14112498346/job/101",
									GHWorkflowRun.Conclusion.FAILURE, 101L )
					);

					when( workflowJobAnnotationsMock.getAnnotations( any(), eq( 101L ) ) )
							.thenReturn( List.of() );
				} )
				.when()
				.payloadFromClasspath( "/workflow-run-completed-failure-schedule.json" )
				.event( GHEvent.WORKFLOW_RUN )
				.then()
				.github( mocks -> {
					verify( zulipClientMock ).sendMessage(
							"stream",
							"hibernate-orm-dev",
							"GitHub workflow failures",
							"**[Hibernate ORM CI](https://github.com/hibernate/hibernate-orm/actions/runs/14112498346)** failed on `main` in hibernate/hibernate-orm."
									+ "\nFailing jobs: **[Build](https://github.com/hibernate/hibernate-orm/actions/runs/14112498346/job/101)**"
					);
				} );
	}

	@Test
	void scheduleFailure_annotationFetchFails_singleJob_showsErrorLine() throws IOException {
		given()
				.github( mocks -> {
					mocks.configFile( "hibernate-github-bot.yml" )
							.fromString( "features: [ NOTIFY_ZULIP_ON_BUILD_FAILURE ]" );

					GHWorkflowRun workflowRunMock = mocks.ghObject( GHWorkflowRun.class, 14112498346L );
					mockFailingJobs( workflowRunMock,
							new JobInfo( "Build",
									"https://github.com/hibernate/hibernate-orm/actions/runs/14112498346/job/101",
									GHWorkflowRun.Conclusion.FAILURE, 101L )
					);

					when( workflowJobAnnotationsMock.getAnnotations( any(), eq( 101L ) ) )
							.thenThrow( new RuntimeException( "API error" ) );
				} )
				.when()
				.payloadFromClasspath( "/workflow-run-completed-failure-schedule.json" )
				.event( GHEvent.WORKFLOW_RUN )
				.then()
				.github( mocks -> {
					verify( zulipClientMock ).sendMessage(
							"stream",
							"hibernate-orm-dev",
							"GitHub workflow failures",
							"**[Hibernate ORM CI](https://github.com/hibernate/hibernate-orm/actions/runs/14112498346)** failed on `main` in hibernate/hibernate-orm."
									+ "\nFailing jobs: **[Build](https://github.com/hibernate/hibernate-orm/actions/runs/14112498346/job/101)**"
									+ "\nInternal bot error: unable to retrieve details"
					);
				} );
	}

	@Test
	void scheduleFailure_annotationFetchFails_multipleJobs_showsSingleErrorLine() throws IOException {
		given()
				.github( mocks -> {
					mocks.configFile( "hibernate-github-bot.yml" )
							.fromString( "features: [ NOTIFY_ZULIP_ON_BUILD_FAILURE ]" );

					GHWorkflowRun workflowRunMock = mocks.ghObject( GHWorkflowRun.class, 14112498346L );
					mockFailingJobs( workflowRunMock,
							new JobInfo( "Build",
									"https://github.com/hibernate/hibernate-orm/actions/runs/14112498346/job/101",
									GHWorkflowRun.Conclusion.FAILURE, 101L ),
							new JobInfo( "Test",
									"https://github.com/hibernate/hibernate-orm/actions/runs/14112498346/job/102",
									GHWorkflowRun.Conclusion.FAILURE, 102L )
					);

					when( workflowJobAnnotationsMock.getAnnotations( any(), eq( 101L ) ) )
							.thenThrow( new RuntimeException( "API error" ) );
					when( workflowJobAnnotationsMock.getAnnotations( any(), eq( 102L ) ) )
							.thenThrow( new RuntimeException( "API error" ) );
				} )
				.when()
				.payloadFromClasspath( "/workflow-run-completed-failure-schedule.json" )
				.event( GHEvent.WORKFLOW_RUN )
				.then()
				.github( mocks -> {
					verify( zulipClientMock ).sendMessage(
							"stream",
							"hibernate-orm-dev",
							"GitHub workflow failures",
							"**[Hibernate ORM CI](https://github.com/hibernate/hibernate-orm/actions/runs/14112498346)** failed on `main` in hibernate/hibernate-orm."
									+ "\nFailing jobs: **[Build](https://github.com/hibernate/hibernate-orm/actions/runs/14112498346/job/101)**, **[Test](https://github.com/hibernate/hibernate-orm/actions/runs/14112498346/job/102)**"
									+ "\nInternal bot error: unable to retrieve details"
					);
				} );
	}

	private static String workflowRunFailurePayload(String repoName, String workflowName, String event) {
		return """
				{
				  "action": "completed",
				  "workflow_run": {
				    "id": 14112498346,
				    "name": "%1$s",
				    "head_branch": "main",
				    "head_sha": "ddbf12d7d8ff89a85c579c98c75358d8e9015cc5",
				    "event": "%3$s",
				    "status": "completed",
				    "conclusion": "failure",
				    "workflow_id": 124546728,
				    "url": "https://api.github.com/repos/hibernate/%2$s/actions/runs/14112498346",
				    "html_url": "https://github.com/hibernate/%2$s/actions/runs/14112498346",
				    "pull_requests": [],
				    "created_at": "2025-03-27T17:05:01Z",
				    "updated_at": "2025-03-27T17:19:44Z",
				    "run_attempt": 1,
				    "run_started_at": "2025-03-27T17:17:28Z",
				    "jobs_url": "https://api.github.com/repos/hibernate/%2$s/actions/runs/14112498346/jobs",
				    "logs_url": "https://api.github.com/repos/hibernate/%2$s/actions/runs/14112498346/logs",
				    "check_suite_url": "https://api.github.com/repos/hibernate/%2$s/check-suites/36324304144",
				    "artifacts_url": "https://api.github.com/repos/hibernate/%2$s/actions/runs/14112498346/artifacts",
				    "cancel_url": "https://api.github.com/repos/hibernate/%2$s/actions/runs/14112498346/cancel",
				    "rerun_url": "https://api.github.com/repos/hibernate/%2$s/actions/runs/14112498346/rerun",
				    "workflow_url": "https://api.github.com/repos/hibernate/%2$s/actions/workflows/124546728",
				    "head_commit": {
				      "id": "ddbf12d7d8ff89a85c579c98c75358d8e9015cc5",
				      "message": "Some commit",
				      "timestamp": "2025-03-27T16:54:54Z",
				      "author": { "name": "Test", "email": "test@test.com" },
				      "committer": { "name": "Test", "email": "test@test.com" }
				    },
				    "repository": {
				      "id": 123456, "name": "%2$s", "full_name": "hibernate/%2$s",
				      "private": false, "owner": { "login": "hibernate", "id": 348262 },
				      "html_url": "https://github.com/hibernate/%2$s"
				    },
				    "head_repository": {
				      "id": 123456, "name": "%2$s", "full_name": "hibernate/%2$s",
				      "private": false, "owner": { "login": "hibernate", "id": 348262 },
				      "html_url": "https://github.com/hibernate/%2$s"
				    }
				  },
				  "workflow": {
				    "id": 124546728, "name": "%1$s",
				    "path": ".github/workflows/ci.yml", "state": "active"
				  },
				  "repository": {
				    "id": 123456, "name": "%2$s", "full_name": "hibernate/%2$s",
				    "private": false, "owner": { "login": "hibernate", "id": 348262 },
				    "html_url": "https://github.com/hibernate/%2$s"
				  },
				  "installation": { "id": 15390286 }
				}
				""".formatted( workflowName, repoName, event );
	}

	private record JobInfo(String name, String htmlUrl, GHWorkflowRun.Conclusion conclusion, long id) {
		JobInfo(String name, String htmlUrl, GHWorkflowRun.Conclusion conclusion) {
			this( name, htmlUrl, conclusion, 0 );
		}
	}

	@SuppressWarnings("unchecked")
	private void mockFailingJobs(GHWorkflowRun workflowRunMock, JobInfo... jobs) {
		PagedIterable<GHWorkflowJob> iterable = mock( PagedIterable.class );
		when( workflowRunMock.listJobs() ).thenReturn( iterable );
		PagedIterator<GHWorkflowJob> iterator = mock( PagedIterator.class );
		when( iterable.iterator() ).thenReturn( iterator );

		if ( jobs.length == 0 ) {
			when( iterator.hasNext() ).thenReturn( false );
			return;
		}

		Boolean[] subsequentHasNext = new Boolean[jobs.length];
		for ( int i = 0; i < jobs.length - 1; i++ ) {
			subsequentHasNext[i] = true;
		}
		subsequentHasNext[jobs.length - 1] = false;
		when( iterator.hasNext() ).thenReturn( true, subsequentHasNext );

		GHWorkflowJob[] mockJobs = new GHWorkflowJob[jobs.length];
		for ( int i = 0; i < jobs.length; i++ ) {
			mockJobs[i] = mock( GHWorkflowJob.class );
			when( mockJobs[i].getName() ).thenReturn( jobs[i].name() );
			when( mockJobs[i].getConclusion() ).thenReturn( jobs[i].conclusion() );
			when( mockJobs[i].getHtmlUrl() ).thenReturn( url( jobs[i].htmlUrl() ) );
			when( mockJobs[i].getId() ).thenReturn( jobs[i].id() );
		}
		if ( jobs.length == 1 ) {
			when( iterator.next() ).thenReturn( mockJobs[0] );
		}
		else {
			GHWorkflowJob[] rest = new GHWorkflowJob[jobs.length - 1];
			System.arraycopy( mockJobs, 1, rest, 0, jobs.length - 1 );
			when( iterator.next() ).thenReturn( mockJobs[0], rest );
		}
	}

	private static URL url(String url) {
		try {
			return new URL( url );
		}
		catch (Exception e) {
			throw new RuntimeException( e );
		}
	}

	@SuppressWarnings("unchecked")
	private void mockTriggeringWorkflowRun(GHRepository repoMock, String headSha,
			String triggeringBranch, GHEvent triggeringEvent) throws IOException {
		GHWorkflowRunQueryBuilder queryBuilder = mock( GHWorkflowRunQueryBuilder.class,
				withSettings().defaultAnswer( Answers.RETURNS_SELF ) );
		when( repoMock.queryWorkflowRuns() ).thenReturn( queryBuilder );

		GHWorkflowRun triggeringRun = mock( GHWorkflowRun.class );
		when( triggeringRun.getHeadBranch() ).thenReturn( triggeringBranch );
		when( triggeringRun.getEvent() ).thenReturn( triggeringEvent );

		PagedIterable<GHWorkflowRun> iterable = mock( PagedIterable.class );
		when( queryBuilder.list() ).thenReturn( iterable );
		PagedIterator<GHWorkflowRun> iterator = mock( PagedIterator.class );
		when( iterable.iterator() ).thenReturn( iterator );
		when( iterator.hasNext() ).thenReturn( true, false );
		when( iterator.next() ).thenReturn( triggeringRun );
	}
}
