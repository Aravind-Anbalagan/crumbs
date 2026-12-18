package com.crumbs.trade.controller;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.crumbs.trade.broker.Samco;

@RestController
@RequestMapping("/admin/samco")
public class SamcoSetupController {

    @Autowired
    private Samco samco;

    public record SamcoCredentialsRequest(String apiKey, String apiSecret) {}

    /**
     * One-time setup (and whenever you regenerate keys on the Samco Web Dashboard):
     * 1. Create an app at https://tradeapi.samco.in/app/api-keys
     * 2. Register your Static IP(s) at https://tradeapi.samco.in/app/static-ips
     * 3. POST /admin/samco/save-credentials with {"apiKey": "...", "apiSecret": "..."}
     */
    @PostMapping("/save-credentials")
    public String saveCredentials(@RequestBody SamcoCredentialsRequest req) {
        samco.saveApiCredentials(req.apiKey(), req.apiSecret());
        return "API Key and API Secret saved to DB. Daily auth is now automatic.";
    }

    /**
     * Verifies that POST /session/token succeeds with the stored credentials.
     */
    @PostMapping("/test-session")
    public String testSession() {
        samco.getSamcoSession();
        return "Samco session token generated successfully.";
    }

    /**
     * Diagnostic: calls GET /ip/whoami to confirm the source IP Samco sees
     * from this server matches your registered Static IP on the dashboard.
     */
    @GetMapping("/whoami")
    public String whoAmI() {
        String sessionToken = samco.getSamcoSession();
        return samco.whoAmI(sessionToken);
    }
}
