package dev.saseq.configs;

import dev.saseq.services.UploadStore;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

/**
 * Receives a file from an agent's workspace so it can be attached to a Discord message.
 *
 * {@code curl -sT ./chart.png https://<bot>/files/chart.png} (or a POST with the file as the raw
 * body) answers with one line, {@code upload:<id>}. Pass that value in {@code attachmentUrls} of
 * any send tool, or to {@code store_file}, within the time the answer states. The file's bytes
 * never pass through the model.
 */
@RestController
public class UploadController {

    private final UploadStore store;

    public UploadController(UploadStore store) {
        this.store = store;
    }

    @RequestMapping(path = "/files/{name:.+}", method = {RequestMethod.PUT, RequestMethod.POST})
    public ResponseEntity<String> upload(@PathVariable("name") String name,
                                         @RequestBody(required = false) byte[] body) {
        try {
            String reference = store.save(name, body);
            return ResponseEntity.ok(reference + "\nPass this value in attachmentUrls within "
                    + store.ttlMinutes() + " minutes.\n");
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.status(400).body(ex.getMessage() + "\n");
        } catch (Exception ex) {
            return ResponseEntity.status(500).body("Upload failed: " + ex.getMessage() + "\n");
        }
    }
}
