package org.hibernate.infra.bot;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hibernate.infra.bot.tests.PullRequestMockHelper.mockPagedIterable;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicReference;

import org.hibernate.infra.bot.config.DeploymentConfig;
import org.hibernate.infra.bot.config.RepositoryConfig;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.quarkus.test.junit.QuarkusTest;
import org.kohsuke.github.GHCheckRun;
import org.kohsuke.github.GHCheckRunBuilder;
import org.kohsuke.github.GHCommitPointer;
import org.kohsuke.github.GHEventPayload;
import org.kohsuke.github.GHIssueComment;
import org.kohsuke.github.GHIssueState;
import org.kohsuke.github.GHPullRequest;
import org.kohsuke.github.GHPullRequestCommitDetail;
import org.kohsuke.github.GHRepository;
import org.kohsuke.github.GitHub;

@QuarkusTest
class CheckPullRequestContributionRulesCommentTest {
	private static final String FAILED_INTRO = "Thanks for your pull request!\n\n"
			+ "This pull request does not follow the contribution rules. Could you have a look?\n";
	private static final String PASSED_INTRO = "Thanks for your pull request!\n\n"
			+ "This pull request appears to follow the contribution rules.";

	private final CheckPullRequestContributionRules handler = new CheckPullRequestContributionRules();
	private final GHRepository repository = mock( GHRepository.class );
	private final RepositoryConfig repositoryConfig = new RepositoryConfig();
	private final GitHub gitHub = mock( GitHub.class );
	private final AtomicReference<List<GHIssueComment>> comments = new AtomicReference<>( List.of() );

	@BeforeEach
	void setUp() throws IOException {
		handler.deploymentConfig = mock( DeploymentConfig.class );
		when( repository.getId() ).thenReturn( 456L );
		GHCheckRun checkRun = mock( GHCheckRun.class );
		when( checkRun.getId() ).thenReturn( 42L );
		GHCheckRunBuilder builder = mock( GHCheckRunBuilder.class, RETURNS_SELF );
		when( repository.createCheckRun( "Contribution rules", "head-sha" ) ).thenReturn( builder );
		when( repository.updateCheckRun( 42L ) ).thenReturn( builder );
		when( builder.create() ).thenReturn( checkRun );
	}

	@Test
	void overlappingDeliveriesCreateExactlyOneComment() throws Exception {
		GHPullRequest first = mockPullRequest( "Incomplete" );
		GHPullRequest second = mockPullRequest( "Incomplete" );
		GHIssueComment warning = mock( GHIssueComment.class );
		when( warning.getBody() ).thenReturn( FAILED_INTRO );
		CountDownLatch creatingComment = new CountDownLatch( 1 );
		CountDownLatch finishCreation = new CountDownLatch( 1 );
		when( first.comment( anyString() ) ).thenAnswer( invocation -> {
			creatingComment.countDown();
			assertThat( finishCreation.await( 20, SECONDS ) ).isTrue();
			comments.set( List.of( warning ) );
			return warning;
		} );

		FutureTask<Void> firstRun = delivery( first );
		FutureTask<Void> secondRun = delivery( second );
		Thread firstThread = Thread.ofPlatform().daemon().start( firstRun );
		try {
			assertThat( creatingComment.await( 10, SECONDS ) ).isTrue();
			Thread secondThread = Thread.ofPlatform().daemon().start( secondRun );
			// Hold the first POST open until the second handler reaches the lock or runs to completion.
			var threads = ManagementFactory.getThreadMXBean();
			long deadline = System.nanoTime() + SECONDS.toNanos( 10 );
			while ( !secondRun.isDone() ) {
				var thread = threads.getThreadInfo( secondThread.threadId() );
				if ( thread != null && thread.getLockOwnerId() == firstThread.threadId() ) {
					break;
				}
				assertThat( System.nanoTime() - deadline ).as( "second delivery reached the comment write" ).isNegative();
				secondThread.join( Duration.ofMillis( 10 ) );
			}
		}
		finally {
			finishCreation.countDown();
		}
		firstRun.get( 10, SECONDS );
		secondRun.get( 10, SECONDS );

		verify( first ).comment( anyString() );
		verify( second, never() ).comment( anyString() );
		verify( warning ).update( startsWith( FAILED_INTRO ) );
	}

	@Test
	void laterPassingDeliveryUpdatesExistingWarning() throws Exception {
		GHPullRequest pullRequest = mockPullRequest( "Complete title" );
		GHIssueComment warning = mock( GHIssueComment.class );
		when( warning.getBody() ).thenReturn( FAILED_INTRO );
		comments.set( List.of( warning ) );

		deliver( pullRequest );

		verify( warning ).update( startsWith( PASSED_INTRO ) );
		verify( pullRequest, never() ).comment( anyString() );
	}

	@Test
	void passingDeliveryWithoutExistingWarningCreatesNoComment() throws Exception {
		GHPullRequest pullRequest = mockPullRequest( "Complete title" );

		deliver( pullRequest );

		verify( pullRequest, never() ).comment( anyString() );
	}

	private GHPullRequest mockPullRequest(String title) throws IOException {
		GHPullRequest pullRequest = mock( GHPullRequest.class );
		GHCommitPointer base = mock( GHCommitPointer.class );
		GHCommitPointer head = mock( GHCommitPointer.class );
		when( pullRequest.getId() ).thenReturn( 123L );
		when( pullRequest.getBase() ).thenReturn( base );
		when( base.getRepository() ).thenReturn( repository );
		when( pullRequest.getHead() ).thenReturn( head );
		when( head.getSha() ).thenReturn( "head-sha" );
		when( pullRequest.getState() ).thenReturn( GHIssueState.OPEN );
		when( pullRequest.getTitle() ).thenReturn( title );
		var commits = mockPagedIterable( List.<GHPullRequestCommitDetail>of() );
		when( pullRequest.listCommits() ).thenReturn( commits );
		when( pullRequest.listComments() ).thenAnswer( invocation -> mockPagedIterable( comments.get() ) );
		return pullRequest;
	}

	private FutureTask<Void> delivery(GHPullRequest pullRequest) {
		return new FutureTask<>( () -> {
			deliver( pullRequest );
			return null;
		} );
	}

	private void deliver(GHPullRequest pullRequest) throws IOException {
		GHEventPayload.PullRequest payload = mock( GHEventPayload.PullRequest.class );
		when( payload.getRepository() ).thenReturn( repository );
		when( payload.getPullRequest() ).thenReturn( pullRequest );
		handler.pullRequestChanged( payload, repositoryConfig, null, gitHub );
	}
}
