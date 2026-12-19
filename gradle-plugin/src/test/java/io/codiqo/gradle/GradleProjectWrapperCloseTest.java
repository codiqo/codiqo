package io.codiqo.gradle;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.Test;

import io.codiqo.api.ClassGraphSpec;

class GradleProjectWrapperCloseTest {
    @Test
    void closingAModuleLeavesTheSharedClassGraphOpen() throws Exception {
        ClassGraphSpec shared = mock(ClassGraphSpec.class);
        GradleProjectWrapper module = new GradleProjectWrapper();
        module.setScan(shared);

        module.close();

        verify(shared, never()).close();
    }
}
