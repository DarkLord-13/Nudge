package com.example.nudge.dashboard;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/** Serves the dashboard shell at either spelling of its base path. */
@Controller
class DashboardPageController {
    @GetMapping({"/app", "/app/"})
    String dashboard() {
        return "forward:/app/index.html";
    }
}
