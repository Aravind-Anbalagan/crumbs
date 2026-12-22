package com.crumbs.trade.controller;

import com.crumbs.trade.broker.Zerodha;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.view.RedirectView;

import java.util.List;

@RestController
@RequestMapping("/api/zerodha")
public class ZerodhaAuthController {

    public record StatusResponse(boolean connected, String userId) {}

    @Autowired
    private Zerodha zerodha;

    @Value("${app.frontend.url:}")
    private String frontendUrl;

    @GetMapping("/login")
    public RedirectView login() {
        return new RedirectView(zerodha.getLoginUrl());
    }

    @GetMapping("/callback")
    public RedirectView callback(
            @RequestParam(name = "request_token", required = false) String requestToken,
            @RequestParam(name = "status", required = false) String status) {

        if (!"success".equalsIgnoreCase(status) || requestToken == null || requestToken.isBlank()) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Zerodha login was not completed (status=" + status + ")"
            );
        }

        zerodha.generateSession(requestToken);
        String baseUrl = frontendUrl != null ? frontendUrl.replaceAll("/+$", "") : "";
        return new RedirectView(baseUrl + "/dashboard/positions?kite=connected");
    }

    @GetMapping("/status")
    public StatusResponse status() {
        boolean valid = zerodha.isSessionValid();
        return new StatusResponse(valid, zerodha.getUserId() != null ? zerodha.getUserId() : "");
    }

    @GetMapping("/positions")
    public List<Zerodha.Position> positions(
            @RequestParam(name = "openOnly", defaultValue = "true") boolean openOnly) {
        return openOnly ? zerodha.getOpenPositions() : zerodha.getNetPositions();
    }

    @GetMapping(value = "/positions/raw", produces = MediaType.APPLICATION_JSON_VALUE)
    public String positionsRaw() {
        return zerodha.getPositionsRaw().toString();
    }
}
