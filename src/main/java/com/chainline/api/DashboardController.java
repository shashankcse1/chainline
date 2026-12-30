package com.chainline.api;

import com.chainline.engine.FailureDashboardService;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/dashboard")
public class DashboardController {
    private final FailureDashboardService dashboard;

    public DashboardController(FailureDashboardService dashboard) {
        this.dashboard = dashboard;
    }

    @GetMapping("/daily-failures")
    public ObjectNode dailyFailures(
            @RequestParam(required = false) Integer days,
            @RequestParam(required = false) String zone) {
        return dashboard.daily(days, zone);
    }
}
