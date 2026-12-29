package com.matrix.search.config;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.servlet.view.RedirectView;

@Controller
public class AdminPageController {
    @GetMapping("/google")
    public String google() {
        return "forward:/google.html";
    }

    @GetMapping("/admin")
    public String admin() {
        return "forward:/admin.html";
    }

    @GetMapping("/{page:admin|google}/")
    public RedirectView removeTrailingSlash(@PathVariable String page) {
        RedirectView redirect = new RedirectView("/" + page, true);
        redirect.setPropagateQueryParams(true);
        return redirect;
    }
}
