package dev.sayhi.agent.platform.access;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/platform")
public class AccessController {
    private final PlatformAccess access;

    public AccessController(PlatformAccess access) {
        this.access = access;
    }

    public record Login(String token) {}

    @GetMapping("/me")
    public PlatformAccess.User me() {
        return access.current();
    }

    @PostMapping("/login")
    public PlatformAccess.User login(@RequestBody Login login) {
        return access.login(login.token());
    }

    @PostMapping("/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void logout() {
        access.logout();
    }
}
