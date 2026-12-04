package com.tongji.is3.poc.registry;

import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.generated.api.ProjectMembersApi;
import com.tongji.is3.poc.generated.model.GrantMemberRequest;
import com.tongji.is3.poc.generated.model.ProjectMemberList;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ProjectMembersController implements ProjectMembersApi {
    private final ProjectMemberships members;
    private final HttpServletRequest request;

    public ProjectMembersController(ProjectMemberships members, HttpServletRequest request) {
        this.members = members;
        this.request = request;
    }

    @Override
    public ResponseEntity<ProjectMemberList> listProjectMembers() {
        return ResponseEntity.ok(members.list(SessionIdentity.require(request)));
    }

    @Override
    public ResponseEntity<ProjectMemberList> grantProjectMember(GrantMemberRequest input) {
        return ResponseEntity.ok(members.grant(SessionIdentity.require(request), input.username()));
    }

    @Override
    public ResponseEntity<ProjectMemberList> revokeProjectMember(String accountId) {
        return ResponseEntity.ok(members.revoke(SessionIdentity.require(request), accountId));
    }
}
