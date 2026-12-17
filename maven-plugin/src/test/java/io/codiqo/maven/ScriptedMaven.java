package io.codiqo.maven;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.util.Deque;
import java.util.List;

import org.apache.maven.shared.invoker.InvocationRequest;
import org.apache.maven.shared.invoker.InvocationResult;
import org.apache.maven.shared.invoker.Invoker;
import org.apache.maven.shared.invoker.MavenInvocationException;
import org.apache.maven.shared.utils.cli.CommandLineException;

import com.google.common.collect.Lists;
import com.google.common.collect.Queues;

/**
 * Maven Invoker without a Maven: each invocation of the fork is answered by the next scripted run, which prints its
 * lines on the request's output or error stream, may write the files the fork reads after it, and ends with its exit
 * code. It starts no process, so a fork's deadline stops nothing, and it keeps every request it was given.
 */
final class ScriptedMaven {
    final List<InvocationRequest> requests = Lists.newArrayList();
    final Invoker invoker;

    ScriptedMaven(Run... runs) throws MavenInvocationException {
        Deque<Run> scripted = Queues.newArrayDeque(List.of(runs));
        invoker = mock(Invoker.class);
        when(invoker.execute(any(InvocationRequest.class))).thenAnswer(call -> {
            InvocationRequest request = call.getArgument(0);
            requests.add(request);
            return exit(scripted.removeFirst().run(request));
        });
    }
    static void out(InvocationRequest request, String... lines) throws IOException {
        for (String line : lines) {
            request.getOutputHandler(null).consumeLine(line);
        }
    }
    static void err(InvocationRequest request, String... lines) throws IOException {
        for (String line : lines) {
            request.getErrorHandler(null).consumeLine(line);
        }
    }
    private static InvocationResult exit(int code) {
        return new InvocationResult() {
            @Override
            public CommandLineException getExecutionException() {
                return null;
            }
            @Override
            public int getExitCode() {
                return code;
            }
        };
    }

    /** one run of the fork's Maven, which answers with its exit code */
    @FunctionalInterface
    interface Run {
        int run(InvocationRequest request) throws Exception;
    }
}
