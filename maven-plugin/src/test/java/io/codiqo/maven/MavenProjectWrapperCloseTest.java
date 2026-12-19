package io.codiqo.maven;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.Test;

import io.codiqo.api.ClassGraphSpec;

class MavenProjectWrapperCloseTest {
    @Test
    void closingAModuleLeavesTheSharedClassGraphOpen() throws Exception {
        ClassGraphSpec shared = mock(ClassGraphSpec.class);
        MavenProjectWrapper module = new MavenProjectWrapper();
        module.setScan(shared);

        module.close();

        verify(shared, never()).close();
    }
}
