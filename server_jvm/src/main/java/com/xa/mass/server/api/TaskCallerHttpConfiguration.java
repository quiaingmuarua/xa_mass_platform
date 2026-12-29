package com.xa.mass.server.api;

import com.xa.mass.server.api.v1.contract.ApiErrorResponse;
import com.xa.mass.server.error.ServerErrorCode;
import com.xa.mass.server.error.ServerException;
import com.xa.mass.server.task.access.TaskCaller;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import java.util.List;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springdoc.core.customizers.OperationCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.MethodParameter;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Hands the caller admitted by {@link AccessKeyFilter} to operations; application services own resource access. */
@Configuration(proxyBeanMethods = false)
public class TaskCallerHttpConfiguration implements WebMvcConfigurer {
    public static final String SECURITY_SCHEME = "accessKey";

    /** Require one of these capabilities, including for platform users. Resource checks stay at the owner. */
    @Target(ElementType.METHOD)
    @Retention(RetentionPolicy.RUNTIME)
    public @interface Capability {
        String[] value();
    }

    @Override public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(admission()).addPathPatterns("/api/**");
    }

    public static HandlerInterceptor admission() {
        return new HandlerInterceptor() {
            @Override public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                Object principal = request.getAttribute(AccessKeyFilter.CALLER_ATTRIBUTE);
                if (!(principal instanceof TaskCaller caller)) {
                    String path = request.getRequestURI().substring(request.getContextPath().length());
                    if (AccessKeyFilter.exemptRequest(request.getMethod(), path)) return true;
                    throw new ServerException(ServerErrorCode.UNAUTHENTICATED, "api.admission", null, null);
                }
                var grant = handler instanceof HandlerMethod method ? method.getMethodAnnotation(Capability.class) : null;
                String uri = request.getRequestURI();
                if (grant == null) {
                    caller.requirePermission("platform.use");
                    return true;
                }
                if (uri.contains(";") || uri.contains("%") || uri.contains("//") || uri.contains("/.")
                        || !java.util.Set.of("GET", "POST", "PUT", "PATCH").contains(request.getMethod())
                        && !("DELETE".equals(request.getMethod()) && (uri.startsWith("/api/v1/me/identities/")
                                || request.getAttribute(AccessKeyFilter.APPLICATION_KEY) != null
                                && uri.matches("/api/v1/llm/ark/v3/contents/generations/tasks/cgt-[0-9a-f]{32}"))))
                    throw new ServerException(ServerErrorCode.TASK_ACCESS_DENIED, "api.admission", null, null);
                if (java.util.Arrays.stream(grant.value()).noneMatch(p ->
                        p.isEmpty() || (p.equals("platform.manage") ? caller.managesPlatform() : caller.hasPermission(p))))
                    throw new ServerException(ServerErrorCode.TASK_ACCESS_DENIED, "api.admission", null, null);
                return true;
            }
        };
    }

    @Bean
    OperationCustomizer taskCallerDocumentation() {
        return (operation, handler) -> {
            if (java.util.Arrays.stream(handler.getMethodParameters()).noneMatch(p -> p.getParameterType() == TaskCaller.class)) return operation;
            operation.getResponses().addApiResponse("403", errorResponse("Task caller cannot access this resource or operation"));
            return operation;
        };
    }

    @Bean
    OpenApiCustomizer accessKeyDocumentation() {
        return document -> {
            document.getComponents().addSecuritySchemes(SECURITY_SCHEME, new SecurityScheme()
                    .type(SecurityScheme.Type.HTTP).scheme("bearer")
                    .description("Per-user access key from activation or platform management. Provider Prepare requires an enabled supplier with a Group grant. "
                            + "trusted Host and internal Adapter routes use their deployment ingress."));
            document.getComponents().addSecuritySchemes("browserSession", new SecurityScheme()
                    .type(SecurityScheme.Type.APIKEY).in(SecurityScheme.In.COOKIE).name("__Host-xa-mass-session")
                    .description("Same-origin browser session. Pin X-XA-Login on every request and send X-XA-CSRF and Origin for writes."));
            if (document.getPaths() == null) return;
            document.getPaths().forEach((template, item) -> item.readOperationsMap().forEach((method, operation) -> {
                if (template.startsWith("/api/v1/auth/")) {
                    if (template.endsWith("/start")) operation.addSecurityItem(new SecurityRequirement());
                    else if (template.endsWith("/callback") || template.endsWith("/providers") || template.endsWith("/session")) return;
                }
                if (AccessKeyFilter.exemptTemplate(method.name(), template)) {
                    if (!AccessKeyFilter.isPrepare(template) && !template.contains("/enrollments/")) return;
                    operation.addSecurityItem(new SecurityRequirement());
                }
                if (!template.equals("/api/v1/auth/logout"))
                    operation.addSecurityItem(new SecurityRequirement().addList(SECURITY_SCHEME));
                if (!AccessKeyFilter.isPrepare(template) && !template.startsWith("/api/v1/worker-provider/")
                        && !template.startsWith("/api/v1/llm/ark/")
                        && !template.startsWith("/api/v1/llm/v1/") && !template.startsWith("/api/v1/llm/desktop/"))
                    operation.addSecurityItem(new SecurityRequirement().addList("browserSession"));
                if (!operation.getResponses().containsKey("403"))
                    operation.getResponses().addApiResponse("403", errorResponse("Caller lacks operation access"));
                operation.getResponses().addApiResponse("401", errorResponse("Access key is missing or invalid"));
            }));
        };
    }

    private static ApiResponse errorResponse(String description) {
        return new ApiResponse().description(description).content(new Content().addMediaType("application/json",
                new MediaType().schema(new Schema<ApiErrorResponse>().$ref("#/components/schemas/ApiErrorResponse"))));
    }

    @Override public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
        resolvers.add(resolver());
    }

    public static HandlerMethodArgumentResolver resolver() {
        return new HandlerMethodArgumentResolver() {
            @Override public boolean supportsParameter(MethodParameter parameter) { return parameter.getParameterType() == TaskCaller.class; }
            @Override public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer container,
                    NativeWebRequest request, WebDataBinderFactory binder) {
                if (request.getAttribute(AccessKeyFilter.CALLER_ATTRIBUTE, RequestAttributes.SCOPE_REQUEST) instanceof TaskCaller caller)
                    return caller;
                throw new ServerException(ServerErrorCode.UNAUTHENTICATED, "taskCaller.resolve", null, null);
            }
        };
    }
}
