package com.example.req.config;

import com.example.req.project.ProjectHeaderInterceptor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * CORS for the Vite dev server, and the project-header interceptor (r49).
 *
 * <p>The gateway is the normal entry point, but the frontend also talks to req-service directly
 * during development (and the acceptance scripts call it directly to separate a gateway problem
 * from a service problem). Origins are configured, not wildcarded, because credentials are sent.</p>
 *
 * <p>{@link ProjectHeaderInterceptor} is registered here rather than in the interceptor's own
 * config class so the MVC configuration of this service stays in one place — it runs before the
 * platform-wide {@code PermissionInterceptor} (order {@link ProjectHeaderInterceptor#ORDER}),
 * which means a 403 {@code PROJECT_FORBIDDEN} is decided before RBAC looks at the page.</p>
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {

    private final String[] origins;
    private final ProjectHeaderInterceptor projectHeaderInterceptor;

    public WebConfig(@Value("${platform.web.allowed-origins:"
            + "http://localhost:5173,http://127.0.0.1:5173}") String origins,
                     ProjectHeaderInterceptor projectHeaderInterceptor) {
        this.origins = origins.split("\\s*,\\s*");
        this.projectHeaderInterceptor = projectHeaderInterceptor;
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/**")
                .allowedOrigins(origins)
                .allowedMethods("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
                .allowedHeaders("*")
                .exposedHeaders("X-Request-Id")
                .allowCredentials(true)
                .maxAge(3600);
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(projectHeaderInterceptor)
                .addPathPatterns("/**")
                .order(ProjectHeaderInterceptor.ORDER);
    }
}
