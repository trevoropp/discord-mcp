package dev.saseq.configs;

import dev.saseq.services.UploadStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The file upload endpoint, called the way an agent calls it, and the log filter. */
class EndpointTest {

    private UploadStore store;
    private MockMvc mvc;

    @BeforeEach
    void setUp() throws Exception {
        Path dir = Files.createTempDirectory("uploads");
        store = new UploadStore(dir.toString(), "", "120");
        mvc = MockMvcBuilders.standaloneSetup(new UploadController(store)).build();
    }

    @Test
    void anUploadedFileComesBackByItsReference() throws Exception {
        byte[] file = "chart bytes".getBytes();
        String answer = mvc.perform(put("/files/chart.png").content(file))
                .andExpect(status().isOk())
                .andExpect(content().string(startsWith(UploadStore.PREFIX)))
                .andReturn().getResponse().getContentAsString();
        String reference = answer.split("\n")[0];
        UploadStore.Stored stored = store.get(reference);
        assertEquals("chart.png", stored.name());
        assertArrayEquals(file, stored.data());

        // a POST with the file as the body works the same way
        mvc.perform(post("/files/notes.txt").content("hello".getBytes()))
                .andExpect(status().isOk())
                .andExpect(content().string(startsWith(UploadStore.PREFIX)));
    }

    @Test
    void anOversizedUploadIsRefused() throws Exception {
        byte[] tooBig = new byte[(int) UploadStore.MAX_BYTES + 1];
        mvc.perform(put("/files/huge.bin").content(tooBig))
                .andExpect(status().is(413))
                .andExpect(content().string(containsString("8 MB")));
        // refused from the declared size alone, before any of it is read
        mvc.perform(put("/files/huge.bin").header("Content-Length", String.valueOf(5L * 1024 * 1024 * 1024)).content(new byte[10]))
                .andExpect(status().is(413));
    }

    @Test
    void anEmptyUploadIsRefused() throws Exception {
        mvc.perform(put("/files/empty.txt").content(new byte[0]))
                .andExpect(status().isBadRequest())
                .andExpect(content().string(containsString("empty")));
    }

    @Test
    void onlyTheTwoExpectedLinesAreKeptOutOfTheLog() {
        assertTrue(LogNoiseFilter.isNoise("Missing handler for notification type: notifications/initialized"));
        assertTrue(LogNoiseFilter.isNoise("Missing handler for notification type: notifications/roots/list_changed"));
        assertTrue(LogNoiseFilter.isNoise("Failed to handle request: Missing handler for request type: server/discover"));
        assertFalse(LogNoiseFilter.isNoise("Failed to handle request: Missing handler for request type: tools/call"));
        assertFalse(LogNoiseFilter.isNoise("Message webhook returned HTTP 500"));
        assertFalse(LogNoiseFilter.isNoise(null));
    }
}
