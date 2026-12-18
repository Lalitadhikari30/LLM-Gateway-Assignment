package com.rentok.gateway.config;

import com.rentok.gateway.security.AdminAuthInterceptor;
import com.rentok.gateway.security.GatewayAuthInterceptor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class WebConfig implements WebMvcConfigurer {

    private final AdminAuthInterceptor adminAuthInterceptor;
    private final GatewayAuthInterceptor gatewayAuthInterceptor;

    public WebConfig(AdminAuthInterceptor adminAuthInterceptor, GatewayAuthInterceptor gatewayAuthInterceptor) {
        this.adminAuthInterceptor = adminAuthInterceptor;
        this.gatewayAuthInterceptor = gatewayAuthInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(adminAuthInterceptor).addPathPatterns("/admin/**");
        registry.addInterceptor(gatewayAuthInterceptor).addPathPatterns("/v1/**");
    }
}
