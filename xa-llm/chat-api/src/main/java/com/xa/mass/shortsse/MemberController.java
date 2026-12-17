package com.xa.mass.shortsse;

import com.xa.mass.server.api.TaskCallerHttpConfiguration.Capability;
import com.xa.mass.server.api.ApiTags;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.task.access.TaskCaller;
import com.xa.mass.server.user.UserDirectory;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

@Tag(name = ApiTags.TASKS)
@RestController
public final class MemberController {
    @Schema(additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
    public record NewMember(@Schema(pattern = "^[1-9a-z][0-9a-z]{3,8}$", requiredMode = Schema.RequiredMode.REQUIRED)
                            String userId, @Schema(maxLength = 80, requiredMode = Schema.RequiredMode.REQUIRED) String displayName) {}
    public record CreatedMember(String userId, String displayName, String accessKey) {
        @Override public String toString() { return "CreatedMember[" + userId + "]"; }
    }

    private final UserDirectory directory;
    private final ObjectReader reader;

    MemberController(UserDirectory directory, ObjectMapper mapper) {
        this.directory = directory;
        reader = mapper.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    @Operation(summary = "Create a chat-only member and return its initial key once",
            description = "Requires enabled member creation, chat.use, chat access and chat.members.create. Never retry automatically.",
            requestBody = @RequestBody(required = true, content = @Content(mediaType = "application/json",
                    schema = @Schema(implementation = NewMember.class))))
    @ApiResponse(responseCode = "201", description = "Created. The key is shown only in this response.",
            content = @Content(mediaType = "application/json", schema = @Schema(implementation = CreatedMember.class)))
    @ApiResponse(responseCode = "404", description = "Member creation disabled")
    @ApiResponse(responseCode = "400", description = "Invalid request", content = @Content(mediaType = "application/json",
            schema = @Schema(ref = "#/components/schemas/ApiErrorResponse")))
    @ApiResponse(responseCode = "403", description = "Access denied", content = @Content(mediaType = "application/json",
            schema = @Schema(ref = "#/components/schemas/ApiErrorResponse")))
    @ApiResponse(responseCode = "409", description = "Unavailable ID or directory conflict", content = @Content(mediaType = "application/json",
            schema = @Schema(ref = "#/components/schemas/ApiErrorResponse")))
    @ApiResponse(responseCode = "503", description = "User storage unavailable", content = @Content(mediaType = "application/json",
            schema = @Schema(ref = "#/components/schemas/ApiErrorResponse")))
    @Capability("chat.members.create")
    @PostMapping(value = "/api/v1/llm/members", consumes = "application/json")
    public ResponseEntity<CreatedMember> create(@Parameter(hidden = true) TaskCaller caller,
            HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setHeader("Cache-Control", "no-store");
        if (!directory.memberCreationEnabled()) return ResponseEntity.notFound().build();
        caller.requireProject(ChatChannel.PROJECT);
        if (!directory.canCreateMember(caller))
            throw new ServerException(ServerErrorCode.TASK_ACCESS_DENIED, "llm.members", null, null);
        // Reject duplicate fields and coercion independently of the shared mapper defaults.
        String id;
        String name;
        try {
            var input = reader.readTree(request.getInputStream());
            if (input == null || !input.isObject() || input.size() != 2 || !input.path("userId").isString()
                    || !input.path("displayName").isString() || !request.getParameterMap().isEmpty())
                throw invalid();
            id = input.get("userId").asString();
            name = input.get("displayName").asString().strip();
            if (!id.equals(id.strip())) throw invalid();
        } catch (tools.jackson.core.JacksonException malformed) {
            throw invalid();
        }
        var issued = directory.createMember(caller, id, name);
        return ResponseEntity.status(201).body(new CreatedMember(issued.userId(), name, issued.accessKey()));
    }

    private static ServerException invalid() {
        return new ServerException(ServerErrorCode.INVALID_USER_REQUEST, "llm.members", null, null);
    }
}
