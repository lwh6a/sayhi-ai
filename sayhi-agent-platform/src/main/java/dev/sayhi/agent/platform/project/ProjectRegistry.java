package dev.sayhi.agent.platform.project;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.sayhi.agent.api.control.HubInfo;
import dev.sayhi.agent.platform.gateway.HubClient;
import dev.sayhi.agent.platform.project.Project.Mode;
import dev.sayhi.agent.platform.project.Project.RoleRule;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class ProjectRegistry {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final HubClient hubs;

    public ProjectRegistry(JdbcTemplate db, ObjectMapper json, HubClient hubs) {
        this.db = db;
        this.json = json;
        this.hubs = hubs;
    }

    public List<Project> list() {
        return db.query("SELECT * FROM platform_project ORDER BY display_name,project_key", this::map);
    }

    public Project get(String key) {
        var projects = db.query("SELECT * FROM platform_project WHERE project_key=?", this::map, key);
        if (projects.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "项目尚未登记");
        return projects.getFirst();
    }

    @Transactional
    public synchronized Project register(int port, String name) {
        HubInfo info = hubs.inspect(port);
        var project = register(port, name, info);
        db.update("DELETE FROM platform_detached WHERE project_key=?", project.key());
        return project;
    }

    public synchronized void announce(int port, String key) {
        var ports = db.queryForList("SELECT hub_port FROM platform_project WHERE project_key=?", Integer.class, key);
        if (!ports.isEmpty()) {
            if (ports.getFirst() != port) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "请由管理员确认项目端口变更");
            }
            return;
        }
        if (db.queryForObject("SELECT COUNT(*) FROM platform_detached WHERE project_key=?", Integer.class, key) > 0) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "项目已解除登记，请由管理员重新接入");
        }
        HubInfo info = hubs.inspect(port);
        if (!key.equals(info.projectKey())) throw new ResponseStatusException(HttpStatus.CONFLICT, "Hub 身份不匹配");
        register(port, info.projectId(), info);
    }

    private Project register(int port, String name, HubInfo info) {
        var rules = new LinkedHashMap<String, RoleRule>();
        for (var role : info.roles()) rules.put(role.name(), new RoleRule(true, ""));
        var project = new Project(info.projectKey(), name == null || name.isBlank() ? info.projectId() : name.strip(),
                port, true, Mode.OPEN, Mode.OPEN, 0, "", rules);
        validate(project, info);
        try {
            db.update("""
                    INSERT INTO platform_project(project_key,display_name,hub_port,enabled,ask_mode,
                    review_mode,token_limit,agent_sha,role_rules,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?)
                    """, project.key(), project.name(), port, project.enabled(), project.askMode().name(),
                    project.reviewMode().name(), 0L, "", encode(project.roles()), System.currentTimeMillis());
        } catch (DuplicateKeyException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "此项目环境或端口已登记，请从项目设置中修改");
        }
        return project;
    }

    public Project update(String key, Project next) {
        get(key);
        var info = hubs.inspect(next.port());
        if (!key.equals(next.key()) || !key.equals(info.projectKey())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "目标 Hub 与登记的项目或环境不一致");
        }
        validate(next, info);
        try {
            db.update("""
                    UPDATE platform_project SET display_name=?,hub_port=?,enabled=?,ask_mode=?,review_mode=?,
                    token_limit=?,agent_sha=?,role_rules=?,updated_at=? WHERE project_key=?
                    """, next.name().strip(), next.port(), next.enabled(), next.askMode().name(), next.reviewMode().name(),
                    next.tokenLimit(), next.agentSha(), encode(next.roles()), System.currentTimeMillis(), key);
        } catch (DuplicateKeyException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "目标端口已被其他项目占用");
        }
        return get(key);
    }

    private void validate(Project project, HubInfo info) {
        if (project.name() == null || project.name().isBlank() || project.name().length() > 100
                || project.tokenLimit() < 0 || project.askMode() == null || project.reviewMode() == null
                || project.roles() == null || project.agentSha() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请检查项目名称、流程和 Token 上限");
        }
        if (!project.agentSha().isBlank() && !project.agentSha().equals(info.agentSha())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "角色资料已变化，请核对当前版本");
        }
        if (project.roles().size() != info.roles().size()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Hub 的角色已变化，请刷新项目");
        }
        for (var role : info.roles()) {
            var rule = project.roles().get(role.name());
            if (rule == null || rule.model() == null || (!rule.model().isBlank() && !info.allowedModels().contains(rule.model()))) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请为 " + role.name() + " 选择已允许的模型");
            }
        }
    }

    private String encode(Map<String, RoleRule> roles) {
        try {
            return json.writeValueAsString(roles);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法保存角色设置", e);
        }
    }

    private Project map(ResultSet rs, int row) throws SQLException {
        try {
            return new Project(rs.getString("project_key"), rs.getString("display_name"), rs.getInt("hub_port"),
                    rs.getBoolean("enabled"), Mode.valueOf(rs.getString("ask_mode")), Mode.valueOf(rs.getString("review_mode")),
                    rs.getLong("token_limit"), rs.getString("agent_sha"),
                    json.readValue(rs.getString("role_rules"), new TypeReference<>() {}));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法读取角色设置", e);
        }
    }

    /** 管理员解除登记后，Hub 的重启或定期登记不能恢复默认开放策略。 */
    @Transactional
    public synchronized void detach(String key) {
        if (db.update("DELETE FROM platform_project WHERE project_key=?", key) > 0) {
            db.update("INSERT INTO platform_detached(project_key) VALUES(?)", key);
        }
    }
}
