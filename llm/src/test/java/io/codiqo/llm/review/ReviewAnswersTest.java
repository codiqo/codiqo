package io.codiqo.llm.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;

import org.apache.commons.lang3.StringUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.google.common.collect.Lists;
import com.google.common.collect.Sets;

import io.codiqo.api.RunArgs;
import io.codiqo.api.review.CodeAnswer;
import io.codiqo.api.review.CodeNavigation;
import io.codiqo.api.review.CodeReference;
import io.codiqo.llm.NoopLog;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class ReviewAnswersTest {
    private static final String REVIEW = """
            {"blocking":[],"major":[],"minor":[],"unitLabels":[],"observations":["adds a cancel endpoint"],"notChecked":[]}""";
    /** a review timeout short enough for a test to wait it out */
    private static final Duration SHORT_REVIEW = Duration.ofMillis(300);
    /** the one unit a labelling turn here is asked about */
    private static final List<ReviewUnit> U1 = List.of(new ReviewUnit("U1", "a/Service.java", "handle(Request)", "MODIFY", "12-30"));
    private static final String OTHER_REVIEW = """
            {"blocking":[],"major":[],"minor":[],"unitLabels":[{"file":"a/Refunds.java","signature":"refund(Order)","category":"ROUTINE","reason":"adds a guard"}],
             "observations":["adds a refund endpoint"],"notChecked":[]}""";

    /** the names the agents here call the tools by, none of them OpenCode's, so a refusal is seen to use the ones it was given */
    private static final UnaryOperator<String> NAMING = name -> "runtime_" + name;

    private final JsonMapper mapper = JsonMapper.builder().build();
    private ReviewAnswers answers;

    @BeforeEach
    void start() {
        RunArgs args = new RunArgs();
        args.setReviewAnswerAttempts(2);
        answers = new ReviewAnswers(args, Optional.empty(), NAMING, new NoopLog());
        answers.expectFromAnySession(new ReviewerAnswerKind());
    }
    @Test
    void theAnswerToolsAreListedWithTheirSchemas() {
        List<ReviewAnswers.ListedTool> tools = answers.tools();

        assertEquals(List.of("submit_review", "submit_answer", "submit_labels", "submit_triage", "submit_test_failures", ReviewAnswers.REVIEWS_TOOL),
                tools.stream().map(ReviewAnswers.ListedTool::getName).toList());
        assertEquals(List.of("blocking", "major", "minor", "unitLabels", "observations", "notChecked"),
                tools.getFirst().getInputSchema().path("required").valueStream().map(JsonNode::asString).toList());
    }
    /**
     * A reviewer's first accepted review is its answer: the coordinator once continued a reviewer that had answered with
     * "reply with an empty report", and a reply taking the review's place would have dropped its findings.
     */
    @Test
    void aReviewIsTakenFromAnySessionAndTheFirstOneStands() throws Exception {
        ReviewAnswers.Reply first = call("ses_r1", "submit_review", REVIEW);
        ReviewAnswers.Reply second = call("ses_r1", "submit_review", OTHER_REVIEW);

        assertFalse(first.isError(), first.toString());
        assertTrue(second.getText().contains("already accepted"), second.toString());
        assertEquals(List.of("adds a cancel endpoint"), answers.accepted("ses_r1", ReviewerAnswerKind.ReviewerAnswer.class).orElseThrow().getParsed().getObservations());
        assertEquals(Optional.empty(), answers.state("ses_r1").getRefusal());
    }
    /**
     * Reviews submitted at the same moment are each taken without waiting on another session's: a check that locked the
     * other slots while holding its own deadlocked two reviewers that answered together, until the review timed out.
     */
    @Test
    void reviewsSubmittedTogetherAreAllTaken() throws Exception {
        int reviewers = 8;
        ExecutorService pool = Executors.newFixedThreadPool(reviewers);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<ReviewAnswers.Reply>> calls = Lists.newArrayList();
            for (int i = 0; i < reviewers; i++) {
                String session = "ses_r" + i;
                calls.add(pool.submit(() -> {
                    start.await();
                    return call(session, "submit_review", REVIEW);
                }));
            }
            start.countDown();

            for (Future<ReviewAnswers.Reply> call : calls) {
                assertFalse(call.get(10, TimeUnit.SECONDS).isError());
            }
        } finally {
            pool.shutdownNow();
        }
    }
    /** a review submitted after the coordinator's answer is one the answer left out, its bugs with it */
    @Test
    void aReviewAfterTheAnswerIsCountedAsLeftOut() throws Exception {
        answers.expect("ses_coordinator", kind(AnswerTool.ANSWER, arguments -> arguments));
        call("ses_r1", "submit_review", REVIEW);
        call("ses_coordinator", ReviewAnswers.REVIEWS_TOOL, "{}");
        assertFalse(call("ses_coordinator", "submit_answer", "{}").isError());
        assertEquals(List.of(), answers.reviewersAfterAnswer("ses_coordinator"));

        call("ses_r2", "submit_review", OTHER_REVIEW);

        assertEquals(List.of("ses_r2"), answers.reviewersAfterAnswer("ses_coordinator"));
    }
    /**
     * An answer waits inside its call for a sub-agent that runs without having reviewed, at most the review timeout, after
     * which it is turned away without counting against its attempts: the one attempt here still takes the next answer.
     */
    @Test
    void anAnswerWaitsForARunningReviewerAtMostTheReviewTimeout() throws Exception {
        RunArgs args = new RunArgs();
        args.setReviewAnswerAttempts(1);
        args.setReviewTimeout(SHORT_REVIEW);
        answers = new ReviewAnswers(args, Optional.empty(), NAMING, new NoopLog());
        answers.expect("ses_coordinator", kind(AnswerTool.ANSWER, arguments -> arguments));
        Set<String> running = Sets.newConcurrentHashSet(List.of("ses_r1"));
        answers.watchReviewers(_ -> running);

        ReviewAnswers.Reply turnedAway = call("ses_coordinator", "submit_answer", "{}");
        assertTrue(turnedAway.getText().contains("[ses_r1] are still reviewing after " + SHORT_REVIEW), turnedAway.getText());

        running.clear();
        assertFalse(call("ses_coordinator", "submit_answer", "{}").isError());
    }
    /** a refused call says what is wrong, and a corrected call in the same turn is the answer */
    @Test
    void aRefusedAnswerSaysWhatIsWrongAndCanBeCorrected() throws Exception {
        answers.expect("ses_fork", new LabelsAnswerKind(U1));

        ReviewAnswers.Reply refused = call("ses_fork", "submit_labels", "{\"labels\":[]}");
        assertTrue(refused.isError(), refused.toString());
        assertTrue(refused.getText().contains("labels: U1 has no label") && refused.getText().contains("call runtime_submit_labels again"), refused.getText());
        assertEquals(Optional.of("labels: U1 has no label"), answers.state("ses_fork").getRefusal());

        ReviewAnswers.Reply corrected = call("ses_fork", "submit_labels", "{\"labels\":[{\"id\":\"U1\",\"category\":\"ROUTINE\"}]}");
        assertFalse(corrected.isError(), corrected.toString());
        assertEquals("U1", answers.accepted("ses_fork", UnitLabels.class).orElseThrow().getParsed().getLabels().getFirst().getId());
        assertEquals(Optional.empty(), answers.state("ses_fork").getRefusal(), "an answer that was accepted in the end is not a refused one");
    }
    /** an agent that keeps sending a wrong answer gets the configured calls, and its answer stays refused after them */
    @Test
    void anAnswerRefusedOnEveryAttemptStaysRefused() throws Exception {
        answers.expect("ses_fork", new LabelsAnswerKind(U1));

        call("ses_fork", "submit_labels", "{\"labels\":[]}");
        ReviewAnswers.Reply last = call("ses_fork", "submit_labels", "{\"labels\":[]}");
        ReviewAnswers.Reply late = call("ses_fork", "submit_labels", "{\"labels\":[{\"id\":\"U1\",\"category\":\"ROUTINE\"}]}");

        assertTrue(last.getText().contains("That was the last call read"), last.getText());
        assertTrue(late.isError() && late.getText().contains("refused 2 times"), late.getText());
        assertEquals(Optional.empty(), answers.accepted("ses_fork", UnitLabels.class));
        assertEquals(Optional.of("labels: U1 has no label"), answers.state("ses_fork").getRefusal());
    }
    /** what Jackson cannot read is named by the answer's own path, never by the Java classes the path runs through */
    @Test
    void anUnreadableValueIsNamedByItsPathInTheAnswer() throws Exception {
        ReviewAnswers.Reply refused = call("ses_r1", "submit_review", """
                {"blocking":[],"major":[],"minor":[],"unitLabels":["Router.route (ROUTINE)"],"observations":[],"notChecked":[]}""");

        assertTrue(refused.getText().startsWith("Refused: unitLabels[0]: "), refused.getText());
    }
    /**
     * A fork carries the coordinator's prompt, which names the coordinator's tool, so calling it by mistake is turned
     * away with the right tool's name and costs the fork none of its attempts.
     */
    @Test
    void aCallForAnotherToolThanTheOneAskedForIsTurnedAwayWithoutCounting() throws Exception {
        answers.expect("ses_fork", new LabelsAnswerKind(U1));

        ReviewAnswers.Reply refused = call("ses_fork", "submit_answer", "{\"tasks\":[]}");
        call("ses_fork", "submit_answer", "{\"tasks\":[]}");
        call("ses_fork", "submit_answer", "{\"tasks\":[]}");
        ReviewAnswers.Reply corrected = call("ses_fork", "submit_labels", "{\"labels\":[{\"id\":\"U1\",\"category\":\"ROUTINE\"}]}");

        assertTrue(refused.getText().contains("this turn is answered with runtime_submit_labels, not runtime_submit_answer"), refused.getText());
        assertFalse(corrected.isError(), corrected.toString());
        assertTrue(answers.accepted("ses_fork", UnitLabels.class).isPresent());
    }
    /** the coordinator's answer merges the reviews, so it is turned away until the coordinator has read every one of them */
    @Test
    void theCoordinatorAnswersOnlyOnceItReadTheReviews() throws Exception {
        answers.expect("ses_coordinator", kind(AnswerTool.ANSWER, arguments -> arguments));
        call("ses_r1", "submit_review", REVIEW);

        ReviewAnswers.Reply unread = call("ses_coordinator", "submit_answer", "{\"tasks\":[]}");
        call("ses_coordinator", ReviewAnswers.REVIEWS_TOOL, "{\"unitLabels\":true}");
        ReviewAnswers.Reply stillUnread = call("ses_coordinator", "submit_answer", "{\"tasks\":[]}");
        call("ses_coordinator", ReviewAnswers.REVIEWS_TOOL, "{}");
        ReviewAnswers.Reply read = call("ses_coordinator", "submit_answer", "{\"tasks\":[]}");

        assertTrue(unread.getText().contains("submitted reviews you have not read"), unread.getText());
        assertTrue(stillUnread.getText().contains("submitted reviews you have not read"), "the labels alone are not the reviews");
        assertFalse(read.isError(), read.toString());
        assertEquals(Optional.empty(), answers.state("ses_coordinator").getRefusal(), "neither turned-away call counts as a refused answer");
    }
    @Test
    void argumentsThatAreNotAnObjectAreRefused() {
        ReviewAnswers.Reply refused = answers.call(Optional.of("ses_r1"), "submit_review", mapper.getNodeFactory().stringNode(REVIEW));

        assertTrue(refused.getText().startsWith("Refused: the arguments are not a JSON object"), refused.getText());
        assertEquals(Optional.of("the arguments are not a JSON object"), answers.state("ses_r1").getRefusal());
    }
    /** the coordinator calling a fork's tool during its own review is turned away without any answer being touched */
    @Test
    void aSessionAskedForNothingIsTurnedAway() throws Exception {
        ReviewAnswers.Reply refused = call("ses_unknown", "submit_labels", "{\"labels\":[]}");

        assertTrue(refused.isError() && refused.getText().contains("nobody asked this session"), refused.toString());
        assertEquals(Optional.empty(), answers.state("ses_unknown").getRefusal());
    }
    /**
     * The coordinator reads the reviews from the server, since a subagent's reply text is only the end of its turn: each
     * with its session, so it can tell the areas apart, and without the unit labels, which only the labelling turn asks for.
     */
    @Test
    void theCoordinatorReadsTheReviewsSubmitted() throws Exception {
        call("ses_r1", "submit_review", REVIEW);
        call("ses_r2", "submit_review", OTHER_REVIEW);

        JsonNode reviews = mapper.readTree(call("ses_coordinator", ReviewAnswers.REVIEWS_TOOL, "{}").getText());
        JsonNode labels = mapper.readTree(call("ses_fork", ReviewAnswers.REVIEWS_TOOL, "{\"unitLabels\":true}").getText());

        assertEquals(List.of("ses_r1", "ses_r2"), reviews.valueStream().map(review -> review.path("sessionID").asString()).toList());
        assertEquals(List.of("adds a cancel endpoint", "adds a refund endpoint"), reviews.valueStream().map(review -> review.path("observations").get(0).asString()).toList());
        assertFalse(reviews.get(1).has("unitLabels"), reviews.toString());
        assertEquals("refund(Order)", labels.get(1).path("unitLabels").get(0).path("signature").asString());
        assertFalse(labels.get(1).has("observations"), labels.toString());
    }
    /** an answer cannot be matched to its session without the session the call names, so none is read after it */
    @Test
    void aCallThatNamesNoSessionIsRefused() throws Exception {
        ReviewAnswers.Reply refused = answers.call(Optional.empty(), "submit_review", mapper.readTree(REVIEW));

        assertTrue(refused.isError() && refused.getText().contains("a call to runtime_submit_review named no calling session"), refused.getText());
        IllegalStateException err = answers.state("ses_r1").getUnreadable().orElseThrow();
        assertTrue(err.getMessage().contains("no answer can be matched to its session"), err.getMessage());
        assertEquals(err.getMessage(), assertThrows(IllegalStateException.class, () -> answers.accepted("ses_r1", ReviewerAnswerKind.ReviewerAnswer.class)).getMessage());
    }
    /** a read that fails on its own is Codiqo's failure: the review fails with it rather than the agent being told to retry */
    @Test
    void aReadThatFailsOnItsOwnFailsTheReview() throws Exception {
        answers.expect("ses_fork", kind(AnswerTool.LABELS, _ -> {
            throw new IllegalStateException("index out of date");
        }));

        ReviewAnswers.Reply failed = call("ses_fork", "submit_labels", "{\"labels\":[]}");

        assertTrue(failed.getText().contains("error on Codiqo's side"), failed.getText());
        IllegalStateException err = answers.state("ses_fork").getUnreadable().orElseThrow();
        assertEquals("index out of date", err.getCause().getMessage());
        assertEquals("index out of date", assertThrows(IllegalStateException.class, () -> answers.accepted("ses_fork", UnitLabels.class)).getCause().getMessage(),
                "an unreadable answer is not one the session never gave");
    }
    @Test
    void theNavigationToolsAreListedWhenTheReviewHasANavigation() {
        navigating(new FakeNavigation(List.of()));

        assertEquals(List.of("submit_review", "submit_answer", "submit_labels", "submit_triage", "submit_test_failures", ReviewAnswers.REVIEWS_TOOL, "find_callers", "find_references", "find_implementations", "find_definition"),
                answers.tools().stream().map(ReviewAnswers.ListedTool::getName).toList());
    }
    @Test
    void aNavigationCallAnswersWithThePlacesFound() throws Exception {
        navigating(new FakeNavigation(List.of(new CodeReference("a/Orders.java", 40, "cancel", "40: refunds.refund(order);"),
                new CodeReference("a/Batch.java", 12, "run", "12: refunds.refund(next);"))));

        ReviewAnswers.Reply result = call("ses_reviewer", "find_callers", "{\"path\":\"a/Refunds.java\",\"line\":7,\"symbol\":\"refund\"}");
        assertFalse(result.isError());
        assertEquals("""
                2 callers of `refund` at a/Refunds.java:7:
                a/Orders.java:40 in cancel
                40: refunds.refund(order);
                a/Batch.java:12 in run
                12: refunds.refund(next);""", result.getText());
    }
    /** an agent counts lines from a diff or an earlier listing and names one a few lines off: it is told where the name was found */
    @Test
    void aNavigationCallSaysWhenTheSymbolWasFoundOnAnotherLine() throws Exception {
        navigating(new FakeNavigation(9, List.of(new CodeReference("a/Orders.java", 40, "cancel", "40: refunds.refund(order);"))));

        assertEquals("""
                `refund` is not on line 7 of a/Refunds.java; it was found on line 9, which this answers for.
                1 callers of `refund` at a/Refunds.java:9:
                a/Orders.java:40 in cancel
                40: refunds.refund(order);""", call("ses_reviewer", "find_callers", "{\"path\":\"a/Refunds.java\",\"line\":7,\"symbol\":\"refund\"}").getText());
    }
    /** the file asked about does not hold the symbol, so the answer names no line of it */
    @Test
    void aNavigationCallSaysWhenTheSymbolWasFoundByItsName() throws Exception {
        navigating(new FakeNavigation(CodeAnswer.byName(List.of()).getLine(), List.of(new CodeReference("com.lib.AbstractJob (jobs-1.jar)", 12, "", "12: public abstract class AbstractJob {"))));

        assertEquals("""
                `AbstractJob` was not found as written at line 7 of a/Refunds.java, so it was looked for by its name on the classpath of that file's module: 1 declarations.
                com.lib.AbstractJob (jobs-1.jar):12
                12: public abstract class AbstractJob {""", call("ses_reviewer", "find_definition", "{\"path\":\"a/Refunds.java\",\"line\":7,\"symbol\":\"AbstractJob\"}").getText());
    }
    @Test
    void aNavigationCallCarriesThePlacesNote() throws Exception {
        navigating(new FakeNavigation(List.of(new CodeReference("com.lib.Ticket (desk-1.jar)", 9, "", "9: class Ticket(val code: String) {").withNote("this is the class around it"))));

        assertEquals("""
                1 declarations of `code` at a/Refunds.java:7:
                com.lib.Ticket (desk-1.jar):9
                Note: this is the class around it.
                9: class Ticket(val code: String) {""", call("ses_reviewer", "find_definition", "{\"path\":\"a/Refunds.java\",\"line\":7,\"symbol\":\"code\"}").getText());
    }
    @Test
    void aNavigationCallWithNothingFoundSaysSo() throws Exception {
        navigating(new FakeNavigation(List.of()));

        assertEquals("No implementations of `Refunds` at a/Refunds.java:3: nothing implements or overrides it.",
                call("ses_reviewer", "find_implementations", "{\"path\":\"a/Refunds.java\",\"line\":3,\"symbol\":\"Refunds\"}").getText());
    }
    /** a place the agent got wrong is its to correct, and a language server that fails leaves it grep: neither fails the review */
    @Test
    void aNavigationCallThatFailsAnswersWithAnError() throws Exception {
        navigating(new FakeNavigation(new IllegalArgumentException("`refund` is not on line 8 of a/Refunds.java, which reads: }")));
        ReviewAnswers.Reply misplaced = call("ses_reviewer", "find_definition", "{\"path\":\"a/Refunds.java\",\"line\":8,\"symbol\":\"refund\"}");
        assertTrue(misplaced.isError());
        assertEquals("`refund` is not on line 8 of a/Refunds.java, which reads: }", misplaced.getText());

        navigating(new FakeNavigation(new IOException("the language server did not answer: timeout")));
        ReviewAnswers.Reply failed = call("ses_reviewer", "find_definition", "{\"path\":\"a/Refunds.java\",\"line\":7,\"symbol\":\"refund\"}");
        assertTrue(failed.isError());
        assertEquals("No answer: the language server did not answer: timeout. Use grep or read the files instead.", failed.getText());
    }
    @Test
    void aLongListIsCut() throws Exception {
        List<CodeReference> many = IntStream.rangeClosed(1, NavigationTool.MAX_LISTED + 5).mapToObj(line -> new CodeReference("a/Use.java", line, "use", line + ": refund();")).toList();
        navigating(new FakeNavigation(many));

        String answer = call("ses_reviewer", "find_callers", "{\"path\":\"a/Refunds.java\",\"line\":7,\"symbol\":\"refund\"}").getText();
        assertTrue(answer.startsWith((NavigationTool.MAX_LISTED + 5) + " callers of"), answer);
        assertTrue(answer.endsWith("... and 5 more, not listed."), answer);
        assertEquals(NavigationTool.MAX_LISTED, StringUtils.countMatches(answer, " in use"));
    }
    private void navigating(CodeNavigation navigation) {
        answers = new ReviewAnswers(new RunArgs(), Optional.of(navigation), NAMING, new NoopLog());
    }
    private ReviewAnswers.Reply call(String sessionId, String tool, String arguments) {
        return answers.call(Optional.of(sessionId), tool, mapper.readTree(arguments));
    }
    /** an answer kind of the tool whose read is the function, for a test of the server rather than of an answer */
    private static <T> AnswerKind<T> kind(AnswerTool tool, Function<JsonNode, T> read) {
        return new AnswerKind<>() {
            @Override
            public AnswerTool getTool() {
                return tool;
            }
            @Override
            public T read(JsonNode arguments) {
                return read.apply(arguments);
            }
        };
    }

    /** answers every question with the same places, found on the line asked about unless it names another, or fails each one the same way */
    private static final class FakeNavigation implements CodeNavigation {
        private final Optional<Integer> foundOn;
        private final List<CodeReference> found;
        private final Optional<Exception> failure;

        private FakeNavigation(List<CodeReference> found) {
            this(Optional.empty(), found, Optional.empty());
        }
        private FakeNavigation(int foundOn, List<CodeReference> found) {
            this(Optional.of(foundOn), found, Optional.empty());
        }
        private FakeNavigation(Exception failure) {
            this(Optional.empty(), List.of(), Optional.of(failure));
        }
        private FakeNavigation(Optional<Integer> foundOn, List<CodeReference> found, Optional<Exception> failure) {
            this.foundOn = foundOn;
            this.found = found;
            this.failure = failure;
        }
        @Override
        public CodeAnswer callers(String path, int line, String symbol) throws IOException {
            return answer(line);
        }
        @Override
        public CodeAnswer references(String path, int line, String symbol) throws IOException {
            return answer(line);
        }
        @Override
        public CodeAnswer implementations(String path, int line, String symbol) throws IOException {
            return answer(line);
        }
        @Override
        public CodeAnswer definitions(String path, int line, String symbol) throws IOException {
            return answer(line);
        }
        private CodeAnswer answer(int line) throws IOException {
            if (failure.isPresent()) {
                if (failure.get() instanceof IOException io) {
                    throw io;
                }
                throw (RuntimeException) failure.get();
            }
            return new CodeAnswer(foundOn.orElse(line), found);
        }
    }
}
