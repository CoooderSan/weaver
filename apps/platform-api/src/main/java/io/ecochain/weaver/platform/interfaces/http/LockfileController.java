package io.ecochain.weaver.platform.interfaces.http;

import io.ecochain.weaver.platform.application.lockfile.LockfileApi;
import io.ecochain.weaver.platform.application.lockfile.LockfileService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Runtime/operator lock 查询与构建回传；身份走 /internal 的 runtime token
 */
@RestController
@RequestMapping("/internal/v1/lockfiles")
public class LockfileController {
    private final LockfileService lockfiles;
    private final LockfileRequestReader requests;

    /**
     * @param lockfiles 应用服务；不可空
     * @param requests 回传读入；不可空
     */
    public LockfileController(LockfileService lockfiles, LockfileRequestReader requests) {
        this.lockfiles = lockfiles;
        this.requests = requests;
    }

    @GetMapping("/latest")
    public LockfileApi.LatestResponse latest() {
        return lockfiles.latest();
    }

    @GetMapping("/{version:\\d+}")
    public LockfileApi.VersionResponse version(@PathVariable long version) {
        return lockfiles.version(version);
    }

    @GetMapping("/events")
    public LockfileApi.EventListResponse events(@RequestParam(name = "after", defaultValue = "0") long after) {
        return lockfiles.events(after);
    }

    @PostMapping("/retry")
    public ResponseEntity<LockfileApi.LatestResponse> retry(HttpServletRequest request) {
        return ResponseEntity.accepted().body(lockfiles.retry(requests.readRetry(request)));
    }

    @PostMapping("/builds")
    public ResponseEntity<LockfileApi.BuildResponse> reportBuild(HttpServletRequest request) {
        return ResponseEntity.ok(lockfiles.reportBuild(requests.readBuild(request)));
    }
}
