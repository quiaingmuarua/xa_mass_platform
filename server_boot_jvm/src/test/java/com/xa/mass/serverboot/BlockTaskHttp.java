package com.xa.mass.serverboot;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

@TestConfiguration(proxyBeanMethods = false)
class BlockTaskHttp {
    @Bean FilterRegistrationBean<jakarta.servlet.Filter> blockedTaskRoutes() {
        var registration = new FilterRegistrationBean<jakarta.servlet.Filter>();
        registration.setFilter((request, response, chain) -> {
            String path = ((HttpServletRequest) request).getRequestURI();
            if (path.startsWith("/api/v1/tasks/") && (path.endsWith("/items:call") || path.endsWith("/results:load") || path.endsWith("/results:take"))) {
                ((HttpServletResponse) response).setStatus(503);
                response.getWriter().write("{}");
            } else chain.doFilter(request, response);
        });
        return registration;
    }
}
