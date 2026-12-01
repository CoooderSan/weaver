package io.ecochain.weaver.platform.interfaces.http;

import io.ecochain.weaver.platform.application.lockfile.LockfileApi;
import io.ecochain.weaver.platform.application.lockfile.LockfileService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 平台用户注册 lock 贡献：只改当前状态，不产生 lockVersion
 */
@RestController
public class LockContributionController {
    private final LockfileService lockfiles;
    private final LockfileRequestReader requests;

    /**
     * @param lockfiles 应用服务；不可空
     * @param requests 请求读入；不可空
     */
    public LockContributionController(LockfileService lockfiles, LockfileRequestReader requests) {
        this.lockfiles = lockfiles;
        this.requests = requests;
    }

    @PostMapping("/api/v1/lockfiles/contributions")
    public ResponseEntity<LockfileApi.ContributionResponse> register(HttpServletRequest request) {
        LockfileApi.ContributionCommand command = requests.readContribution(request);
        LockfileApi.ContributionResponse body = lockfiles.register(command);
        return ResponseEntity.status(body.created() ? HttpStatus.CREATED : HttpStatus.OK).body(body);
    }
}
