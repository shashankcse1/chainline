package com.chainline.api;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
public class UiController {
    @GetMapping({
        "/",
        "/connections",
        "/scripts",
        "/workflows",
        "/workflows/{id}",
        "/runs",
        "/runs/{id}",
        "/failures",
        "/audit"
    })
    public String index() {
        return "forward:/index.html";
    }
}
