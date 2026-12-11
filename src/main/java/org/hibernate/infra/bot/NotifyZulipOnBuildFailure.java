package org.hibernate.infra.bot;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.zip.ZipInputStream;

import jakarta.inject.Inject;

import org.hibernate.infra.bot.config.DeploymentConfig;
import org.hibernate.infra.bot.config.Feature;
import org.hibernate.infra.bot.config.RepositoryConfig;
import org.hibernate.infra.bot.util.Streams;
import org.hibernate.infra.bot.util.WorkflowJobAnnotations;
import org.hibernate.infra.bot.zulip.ZulipClient;

import io.quarkiverse.githubapp.ConfigFile;
import io.quarkiverse.githubapp.GitHubEvent;
import io.quarkiverse.githubapp.event.WorkflowRun;
import io.quarkus.logging.Log;
import io.vertx.core.json.JsonObject;
import org.eclipse.microprofile.rest.client.inject.RestClient;
import org.kohsuke.github.GHArtifact;
import org.kohsuke.github.GHEvent;
import org.kohsuke.github.GHEventPayload;
import org.kohsuke.github.GHRepository;
import org.kohsuke.github.GHWorkflowJob;
import org.kohsuke.github.GHWorkflowRun;

public class NotifyZulipOnBuildFailure {

	private static final String DEFAULT_TOPIC = "GitHub workflow failures";
	private static final String DEFAULT_CHANNEL = "hibernate-infra";
	private static final Map<String, String> REPO_TO_CHANNEL = Map.of(
			"hibernate-orm", "hibernate-orm-dev",
			"hibernate-search", "hibernate-search-dev",
			"hibernate-validator", "hibernate-validator-dev",
			"hibernate-reactive", "hibernate-reactive-dev"
	);

	@Inject
	DeploymentConfig deploymentConfig;

	@Inject
	WorkflowJobAnnotations workflowJobAnnotations;

	@RestClient
	ZulipClient zulipClient;

	void workflowRunCompleted(@WorkflowRun.Completed GHEventPayload.WorkflowRun payload, GitHubEvent gitHubEvent,
			@ConfigFile("hibernate-github-bot.yml") RepositoryConfig repositoryConfig) throws IOException {
		if ( !Feature.NOTIFY_ZULIP_ON_BUILD_FAILURE.isEnabled( repositoryConfig ) ) {
			return;
		}

		GHWorkflowRun workflowRun = payload.getWorkflowRun();

		if ( workflowRun.getConclusion() != GHWorkflowRun.Conclusion.FAILURE ) {
			return;
		}

		// GHEvent does not distinguish pull_request_target from other unknown Actions triggers.
		var runMetadata = gitHubEvent.getParsedPayload().getJsonObject( "workflow_run" );
		String event = runMetadata.getString( "event", "" );
		if ( event.equals( "push" ) || event.startsWith( "pull_request" )
				|| ( event.equals( "workflow_dispatch" ) && !dispatchedByBot( gitHubEvent ) ) ) {
			return;
		}

		GHRepository repository = payload.getRepository();
		String repoFullName = repository.getFullName();
		String channel = resolveChannel( repositoryConfig, repository, workflowRun, runMetadata.getString( "path" ) );
		String topic = resolveTopic( repositoryConfig );
		String branch = resolveBranch( workflowRun, repository );
		StringBuilder message = new StringBuilder(
				"**[%s](%s)** failed on `%s` in %s.".formatted(
						workflowRun.getName(),
						workflowRun.getHtmlUrl().toString(),
						branch,
						repoFullName
				) );
		appendFailingJobs( message, workflowRun, repository );

		if ( deploymentConfig.isDryRun() ) {
			Log.infof( "Zulip notification (dry run) - channel: %s, topic: %s, message: %s",
					channel, topic, message.toString() );
			return;
		}

		try {
			zulipClient.sendMessage( "stream", channel, topic, message.toString() );
		}
		catch (RuntimeException e) {
			Log.errorf( e, "Failed to send Zulip notification for %s workflow run %s",
					repoFullName, workflowRun.getHtmlUrl() );
		}
	}

	// The original actor identifies who dispatched the run, including on subsequent reruns.
	private static boolean dispatchedByBot(GitHubEvent event) {
		var actor = event.getParsedPayload().getJsonObject( "workflow_run" ).getJsonObject( "actor" );
		return actor != null && "Bot".equals( actor.getString( "type" ) );
	}

	private void appendFailingJobs(StringBuilder message, GHWorkflowRun workflowRun, GHRepository repository) {
		try {
			List<GHWorkflowJob> failingJobs = Streams.toStream( workflowRun.listJobs() )
					.filter( job -> job.getConclusion() == GHWorkflowRun.Conclusion.FAILURE )
					.toList();
			if ( !failingJobs.isEmpty() ) {
				message.append( "\nFailing jobs: " );
				for ( int i = 0; i < failingJobs.size(); i++ ) {
					if ( i > 0 ) {
						message.append( ", " );
					}
					GHWorkflowJob job = failingJobs.get( i );
					message.append( "**[%s](%s)**".formatted( job.getName(), job.getHtmlUrl().toString() ) );
				}
			}
			appendFailureCauses( message, repository, failingJobs );
		}
		catch (Exception e) {
			Log.warnf( e, "Failed to retrieve failing jobs for workflow run %s", workflowRun.getJobsUrl() );
		}
	}

	private void appendFailureCauses(StringBuilder message, GHRepository repository,
			List<GHWorkflowJob> failingJobs) {
		boolean fetchFailed = false;
		for ( GHWorkflowJob job : failingJobs ) {
			try {
				for ( WorkflowJobAnnotations.Annotation annotation : workflowJobAnnotations.getAnnotations( repository,
						job.getId() ) ) {
					message.append( "\n" ).append( annotation.title() ).append( ": " ).append( annotation.message() );
				}
			}
			catch (Exception e) {
				Log.warnf( e, "Failed to fetch annotations for job %s (check run %d)", job.getName(), job.getId() );
				fetchFailed = true;
			}
		}
		if ( fetchFailed ) {
			message.append( "\nInternal bot error: unable to retrieve details" );
		}
	}

	private String resolveBranch(GHWorkflowRun workflowRun, GHRepository repository) throws IOException {
		if ( workflowRun.getEvent() != GHEvent.WORKFLOW_RUN ) {
			return workflowRun.getHeadBranch();
		}
		// For workflow_run-triggered runs, head_branch is always the default branch.
		// Find the triggering run (same head_sha, different event type) to get the actual branch.
		try {
			Optional<GHWorkflowRun> triggeringRun = Streams.toStream( repository.queryWorkflowRuns()
					.headSha( workflowRun.getHeadSha() )
					.list() )
					.filter( run -> run.getEvent() != GHEvent.WORKFLOW_RUN )
					.findFirst();
			if ( triggeringRun.isPresent() ) {
				return triggeringRun.get().getHeadBranch();
			}
		}
		catch (Exception e) {
			Log.warnf( e, "Failed to find triggering workflow run for %s, falling back to head branch",
					workflowRun.getHtmlUrl() );
		}
		return workflowRun.getHeadBranch();
	}

	private String resolveChannel(RepositoryConfig repositoryConfig, GHRepository repository, GHWorkflowRun workflowRun,
			String workflowPath) {
		if ( repositoryConfig != null && repositoryConfig.zulipNotification != null
				&& repositoryConfig.zulipNotification.channel.isPresent() ) {
			return repositoryConfig.zulipNotification.channel.get();
		}
		String workflowName = workflowRun.getName();
		if ( workflowName != null
				&& workflowName.toLowerCase( Locale.ROOT ).endsWith( "ci reporting" ) ) {
			return DEFAULT_CHANNEL;
		}
		if ( "hibernate/.github".equals( repository.getFullName() )
				&& ".github/workflows/publish-request-handler.yml".equals( workflowPath ) ) {
			return publishingChannel( workflowRun );
		}
		return REPO_TO_CHANNEL.getOrDefault( repository.getName(), DEFAULT_CHANNEL );
	}

	private String publishingChannel(GHWorkflowRun run) {
		try {
			for ( GHArtifact artifact : run.listArtifacts() ) {
				if ( "publishing-request-metadata".equals( artifact.getName() ) ) {
					String project = artifact.download( stream -> {
						try ( var zip = new ZipInputStream( stream ) ) {
							var file = zip.getNextEntry();
							if ( file == null || !"publishing-request.json".equals( file.getName() ) ) {
								throw new IOException( "Missing publishing-request.json" );
							}
							return new JsonObject( new String( zip.readNBytes( 4096 ), StandardCharsets.UTF_8 ) )
									.getString( "repository" );
						}
					} );
					if ( project != null && project.startsWith( "hibernate/" ) ) {
						return REPO_TO_CHANNEL.getOrDefault( project.substring( "hibernate/".length() ), DEFAULT_CHANNEL );
					}
				}
			}
		}
		catch (IOException | RuntimeException e) {
			Log.warnf( e, "Could not read publishing metadata for workflow run %d", run.getId() );
		}
		return DEFAULT_CHANNEL;
	}

	private String resolveTopic(RepositoryConfig repositoryConfig) {
		if ( repositoryConfig != null && repositoryConfig.zulipNotification != null
				&& repositoryConfig.zulipNotification.topic.isPresent() ) {
			return repositoryConfig.zulipNotification.topic.get();
		}
		return DEFAULT_TOPIC;
	}
}
