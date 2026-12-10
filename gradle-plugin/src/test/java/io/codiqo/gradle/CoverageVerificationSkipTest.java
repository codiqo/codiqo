package io.codiqo.gradle;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;

import org.gradle.api.Task;
import org.gradle.api.logging.Logger;
import org.gradle.api.specs.Spec;
import org.gradle.testing.jacoco.tasks.JacocoCoverageVerification;
import org.gradle.testing.jacoco.tasks.JacocoReport;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * The project's JaCoCo coverage verification reads the data codiqo's agent writes, so the analysis build must not run it,
 * while its reports, which other tasks of the project may read, and every other task run as scheduled.
 */
class CoverageVerificationSkipTest {
    @Test
    @SuppressWarnings("unchecked")
    void skipsTheProjectsCoverageVerificationAlone() {
        JacocoCoverageVerification verification = mock(JacocoCoverageVerification.class);
        when(verification.getPath()).thenReturn(":jacocoTestCoverageVerification");
        JacocoReport report = mock(JacocoReport.class);
        Task other = mock(Task.class);
        Logger log = mock(Logger.class);

        CodiqoGradlePlugin.skipCoverageVerification(List.of(verification, report, other), log);

        ArgumentCaptor<Spec<? super Task>> spec = ArgumentCaptor.forClass(Spec.class);
        verify(verification).onlyIf(anyString(), spec.capture());
        assertFalse(spec.getValue().isSatisfiedBy(verification), "a verification would hold codiqo's coverage to the project's thresholds");
        verify(log).lifecycle(anyString(), (Object) eq(List.of(":jacocoTestCoverageVerification")));

        verifyNoInteractions(report, other);
    }
    @Test
    void logsNothingWithoutAVerification() {
        Logger log = mock(Logger.class);

        CodiqoGradlePlugin.skipCoverageVerification(List.of(mock(JacocoReport.class), mock(Task.class)), log);

        verifyNoInteractions(log);
    }
}
