package io.codiqo.llm.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;

import com.google.common.collect.Lists;
import com.google.common.collect.Maps;

import com.networknt.schema.Error;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Agents that act out a script in place of OpenCode, for tests of a whole local review. Each turn the review sends runs
 * the next scripted step, in the order the review sends them. A step calls the review's tools on the answers the review
 * starts its agents with ({@link ReviewAnswers#call}), naming the calling session, starts reviewers and calls the model
 * through the review's relay. The agents call each tool by a name of their own ({@link #calledName}), so what a review
 * names a tool by is shown to come from its agents. The sessions keep what OpenCode would record of them: the agent, the
 * children, the prompts and how each last turn ended. Every call to an answer tool is checked against the tool's schema
 * first, as OpenCode checks it, so a scripted answer is one OpenCode would let through.
 */
class ScriptedAgents implements ReviewAgents {
    /** how much of an unscripted prompt a failure shows */
    private static final int PROMPT_PREVIEW = 80;
    private static final SchemaRegistry SCHEMAS = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12);

    /** every prompt the review sent, in order; the triage's batches send theirs from threads of their own */
    final List<String> prompts = Collections.synchronizedList(Lists.newArrayList());

    private final Deque<Step> steps;
    /** read by other threads too: a step's late review is submitted from a thread of its own while the coordinator's answer looks at its running sub-agents */
    private final Map<String, Session> sessions = Collections.synchronizedMap(Maps.newLinkedHashMap());
    private final JsonMapper mapper = JsonMapper.builder().build();
    private ReviewEndpoint model;
    private ReviewAnswers answers;
    private boolean closed;
    private int nextId;
    /** the next look at the running reviewers fails, as a call to OpenCode that could not be answered */
    private volatile boolean reviewersUncountable;

    ScriptedAgents(Step... steps) {
        this.steps = new ConcurrentLinkedDeque<>(List.of(steps));
    }
    @Override
    public String calledName(String toolName) {
        return "scripted_" + toolName;
    }
    @Override
    public ReviewSessions start(Path workTree, ReviewEndpoint reviewModel, ReviewAnswers reviewAnswers, List<String> namingRules) {
        this.model = reviewModel;
        this.answers = reviewAnswers;
        return new Sessions();
    }
    /** whether the review stopped its agents */
    boolean isClosed() {
        return closed;
    }
    /** every step the test scripted was run */
    void assertEveryStepRan() {
        assertEquals(List.of(), Lists.newArrayList(steps), "steps the review never ran");
    }
    private String newSession(String agent, Optional<String> parent) {
        String toReturn = "ses_" + (++nextId) + "_" + agent;
        sessions.put(toReturn, new Session(agent, parent));
        return toReturn;
    }
    /** what OpenCode would refuse in the arguments of a call to the tool, as the schema the answer server lists says */
    static List<String> schemaErrors(AnswerTool tool, JsonNode arguments) {
        return SCHEMAS.getSchema(tool.inputSchema().toString()).validate(arguments).stream().map(Error::toString).toList();
    }

    /** what one turn of a session does */
    @FunctionalInterface
    interface Step {
        TurnEnd act(Turn turn) throws IOException;
    }

    /** the turn a step acts in */
    final class Turn {
        final String sessionId;
        final String prompt;
        private boolean outOfTime;

        private Turn(String sessionId, String prompt) {
            this.sessionId = sessionId;
            this.prompt = prompt;
        }
        /** starts a reviewer sub-agent of this turn's session, which ends its turn on its own unless told otherwise */
        String startReviewer() {
            return newSession(OpenCodeReviewConfig.REVIEWER, Optional.of(sessionId));
        }
        /** starts a reviewer as OpenCode 2.3 does, in the background: it is at work until {@link #reports} says otherwise */
        String startBackgroundReviewer() {
            String toReturn = startReviewer();
            sessions.get(toReturn).running = true;
            return toReturn;
        }
        /** a background reviewer finished, its report delivered to the session that started it */
        void reports(String reviewerId) {
            sessions.get(reviewerId).running = false;
        }
        /** the next look at whether this turn's reviewers are still at work fails */
        void reviewersCannotBeCounted() {
            reviewersUncountable = true;
        }
        /** how a reviewer's turn ended, for one that did not stop on its own */
        void ends(String reviewerId, TurnEnd end) {
            sessions.get(reviewerId).lastTurn = end;
        }
        /** this turn does not end within the review timeout */
        void runsOutOfTime() {
            outOfTime = true;
        }
        /** calls one of the review's tools as the given session and returns what the call got back */
        ReviewAnswers.Reply call(String callerId, String tool, String arguments) {
            JsonNode parsed = mapper.readTree(arguments);
            AnswerTool.byToolName(tool).ifPresent(answerTool -> assertEquals(List.of(), schemaErrors(answerTool, parsed),
                    "OpenCode refuses this " + answerTool + " call before it reaches the answer server: " + arguments));
            return answers.call(Optional.of(callerId), tool, parsed);
        }
        /** answers this turn with its tool, after reading the reviewers' reports as a coordinator must */
        void answer(AnswerTool tool, String arguments) {
            if (tool == AnswerTool.ANSWER) {
                call(sessionId, ReviewAnswers.REVIEWS_TOOL, "{}");
            }
            assertFalse(call(sessionId, tool.getToolName(), arguments).isError(), tool + " refused " + arguments);
        }
        /** one call to the model, which the provider behind the review's relay fails ({@link UnavailableProvider}) */
        void callTheModel() throws IOException {
            UnavailableProvider.callThrough(model.getBaseUrl(), model.getApiKey());
        }
    }

    private static final class Session {
        private final String agent;
        private final Optional<String> parent;
        private final List<String> prompts = Lists.newArrayList();
        private TurnEnd lastTurn = TurnEnd.Ending.STOPPED_ON_ITS_OWN;
        private Optional<String> pending = Optional.empty();
        private volatile boolean running;

        private Session(String agent, Optional<String> parent) {
            this.agent = agent;
            this.parent = parent;
        }
    }

    private final class Sessions implements ReviewSessions {
        @Override
        public String createSession(String agent, String title) {
            return newSession(agent, Optional.empty());
        }
        @Override
        public String fork(String sessionId) {
            return newSession(sessions.get(sessionId).agent, Optional.empty());
        }
        @Override
        public void prompt(String sessionId, String text) {
            prompts.add(text);
            sessions.get(sessionId).prompts.add(text);
            sessions.get(sessionId).pending = Optional.of(text);
        }
        @Override
        public boolean awaitTurn(String sessionId, BooleanSupplier answered) throws IOException {
            String prompt = sessions.get(sessionId).pending.orElseThrow(() -> new AssertionError("session " + sessionId + " was waited for without a prompt"));
            sessions.get(sessionId).pending = Optional.empty();
            assertFalse(steps.isEmpty(), "the review sent a turn the test did not script: " + StringUtils.abbreviate(prompt, PROMPT_PREVIEW));

            Turn turn = new Turn(sessionId, prompt);
            sessions.get(sessionId).lastTurn = steps.pop().act(turn);
            return BooleanUtils.negate(turn.outOfTime);
        }
        @Override
        public Set<String> runningSubagents(String sessionId) throws IOException {
            if (reviewersUncountable) {
                reviewersUncountable = false;
                throw new IOException("GET /api/session/active failed with 503");
            }
            synchronized (sessions) {
                return sessions.entrySet().stream()
                        .filter(session -> session.getValue().parent.filter(sessionId::equals).isPresent())
                        .filter(session -> session.getValue().running)
                        .map(Map.Entry::getKey)
                        .collect(Collectors.toSet());
            }
        }
        @Override
        public TurnEnd lastTurn(String sessionId) {
            return sessions.get(sessionId).lastTurn;
        }
        @Override
        public SessionUsage usage(String sessionId) {
            return new SessionUsage(sessionId, sessions.get(sessionId).agent, StringUtils.EMPTY, 0, 0, 0, 0);
        }
        @Override
        public List<SessionUsage> children(String sessionId) {
            synchronized (sessions) {
                return sessions.entrySet().stream()
                        .filter(session -> session.getValue().parent.filter(sessionId::equals).isPresent())
                        .map(session -> usage(session.getKey()))
                        .toList();
            }
        }
        @Override
        public ObjectNode trace(String sessionId) {
            ObjectNode toReturn = mapper.createObjectNode();
            toReturn.putObject("session").put("id", sessionId).put("agent", sessions.get(sessionId).agent);
            ArrayNode messages = toReturn.putArray("messages");
            sessions.get(sessionId).prompts.forEach(prompt -> messages.addObject().put("type", "user").put("text", prompt));
            return toReturn;
        }
        @Override
        public void close() {
            closed = true;
        }
    }
}
