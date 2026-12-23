package io.codiqo.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

import java.util.Date;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import io.codiqo.api.ProjectSpec;
import io.codiqo.api.SourceDates;

class SourceDatesTest {
    private final SourceDates dates = new SourceDates();
    private final ProjectSpec module = mock(ProjectSpec.class);

    @Test
    void theNewestSourceIsKeptWhateverTheOrder() {
        dates.add(module, false, new Date(2));
        dates.add(module, false, new Date(3));
        dates.add(module, false, new Date(1));

        assertEquals(Optional.of(new Date(3)), dates.newest(module));
        assertEquals(Optional.of(new Date(3)), dates.newestMain(module));
    }
    @Test
    void aTestSourceDoesNotDateTheMainSources() {
        dates.add(module, false, new Date(1));
        dates.add(module, true, new Date(2));

        assertEquals(Optional.of(new Date(2)), dates.newest(module));
        assertEquals(Optional.of(new Date(1)), dates.newestMain(module));
    }
    @Test
    void aModuleTheWalkIndexedNothingOfHasNoDate() {
        assertEquals(Optional.empty(), dates.newest(module));
        assertEquals(Optional.empty(), dates.newestMain(module));
    }
}
