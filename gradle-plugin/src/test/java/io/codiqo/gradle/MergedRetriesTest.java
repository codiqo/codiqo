package io.codiqo.gradle;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.gradle.api.plugins.ExtensionContainer;
import org.gradle.api.provider.Property;
import org.junit.jupiter.api.Test;

/**
 * The attempts of a retried test are merged in its report only where the test task retries: merging goes by the test's
 * name, so without retries it would only turn the failing one of several same-named parameterised cases into a flaky one.
 */
class MergedRetriesTest {
    @Test
    void onlyATaskThatRetriesHasItsAttemptsMerged() {
        assertTrue(CodiqoGradlePlugin.retriesTests(test("retry", retry(2))));
        assertFalse(CodiqoGradlePlugin.retriesTests(test("retry", retry(0))), "the plugin retries nothing by default");
        assertFalse(CodiqoGradlePlugin.retriesTests(test("retry", "another plugin's")), "an extension without the setting says nothing about retries");
        assertFalse(CodiqoGradlePlugin.retriesTests(test("other", retry(2))));
    }
    @Test
    void develocitysOwnRetriesCountToo() {
        assertTrue(CodiqoGradlePlugin.retriesTests(test("develocity", new Develocity(retry(2)))));
        assertFalse(CodiqoGradlePlugin.retriesTests(test("develocity", new Develocity(retry(0)))), "Develocity retries nothing by default");
    }
    /** a build must not fail over an extension that only shares a name with a retry plugin's */
    @Test
    void anotherPluginsExtensionOfTheSameNameIsNoRetrySetting() {
        assertFalse(CodiqoGradlePlugin.retriesTests(test("develocity", "another plugin's")));
        assertFalse(CodiqoGradlePlugin.retriesTests(test("retry", new PlainRetry())));
    }
    private static org.gradle.api.tasks.testing.Test test(String name, Object extension) {
        ExtensionContainer extensions = mock(ExtensionContainer.class);
        when(extensions.findByName(name)).thenReturn(extension);

        org.gradle.api.tasks.testing.Test toReturn = mock(org.gradle.api.tasks.testing.Test.class);
        when(toReturn.getExtensions()).thenReturn(extensions);
        return toReturn;
    }
    @SuppressWarnings("unchecked")
    private static Retry retry(int retries) {
        Property<Integer> maxRetries = mock(Property.class);
        when(maxRetries.getOrNull()).thenReturn(retries);
        return new Retry(maxRetries);
    }

    /** the shape of the retry plugin's own extension, which this build does not have on its class path */
    public static final class Retry {
        private final Property<Integer> maxRetries;

        public Retry(Property<Integer> maxRetries) {
            this.maxRetries = maxRetries;
        }
        public Property<Integer> getMaxRetries() {
            return maxRetries;
        }
    }

    /** a retry setting that is no Gradle property */
    public static final class PlainRetry {
        public int getMaxRetries() {
            return 2;
        }
    }

    /** the shape of the extension Develocity adds to a test task */
    public static final class Develocity {
        private final Retry testRetry;

        public Develocity(Retry testRetry) {
            this.testRetry = testRetry;
        }
        public Retry getTestRetry() {
            return testRetry;
        }
    }
}
