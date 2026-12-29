package com.crumbs.trade.broker;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.angelbroking.smartapi.SmartConnect;
import com.angelbroking.smartapi.models.User;
import com.warrenstrange.googleauth.GoogleAuthenticator;

@Component
public class AngelOne {

    private static final Logger logger = LoggerFactory.getLogger(AngelOne.class);

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final String LOGIN_URL =
            "https://apiconnect.angelbroking.com/rest/auth/angelbroking/user/v1/loginByPassword";
    private static final long FAILURE_COOLDOWN_MS = 15_000;

    private volatile SmartConnect smartConnect;
    private volatile User user;
    private volatile LocalDate sessionDate;

    private final ReentrantLock loginLock = new ReentrantLock();
    private volatile long lastFailureTime = 0;

    @Autowired
    private BrokerProxyClient proxyClient;

    @Value("${STATIC_IP:${PROXY_HOST:127.0.0.1}}")
    private String staticIp;

    private final String apiKey     = "7d0kJJe7";
    private final String clientID   = "R705672";
    private final String clientPass = "8889";
    private final String totpKey    = "A5EK2EGRTGRG7DOKSJI6SZG66Q";

    public SmartConnect signIn() {
        LocalDate today = LocalDate.now(IST);
        SmartConnect existing = this.smartConnect;
        if (existing != null && this.user != null && today.equals(this.sessionDate)) {
            return existing;
        }

        // Fail fast if a login attempt just failed, preventing thread pile-ups
        if (System.currentTimeMillis() - lastFailureTime < FAILURE_COOLDOWN_MS) {
            throw new RuntimeException("Angel login in cooldown after recent failure");
        }

        boolean acquired = false;
        try {
            acquired = loginLock.tryLock(5, TimeUnit.SECONDS);
            if (!acquired) {
                throw new RuntimeException("Angel login already in progress");
            }

            // Re-check after acquiring lock
            today = LocalDate.now(IST);
            existing = this.smartConnect;
            if (existing != null && this.user != null && today.equals(this.sessionDate)) {
                return existing;
            }

            logger.info("Logging in to Angel One (VIA PROXY for IP Binding)...");
            GoogleAuthenticator gAuth = new GoogleAuthenticator();
            SmartConnect candidate = new SmartConnect(apiKey);

            int maxRetry = 3;
            long waitTime = 1500;

            for (int attempt = 1; attempt <= maxRetry; attempt++) {
                // Zero-pad so leading zeros in 6-digit TOTP codes are preserved
                String code = String.format("%06d", gAuth.getTotpPassword(totpKey));
                try {
                    JSONObject loginBody = new JSONObject();
                    loginBody.put("clientcode", clientID);
                    loginBody.put("password", clientPass);
                    loginBody.put("totp", code);

                    HttpRequest loginReq = HttpRequest.newBuilder(URI.create(LOGIN_URL))
                            .timeout(Duration.ofSeconds(15))
                            .POST(HttpRequest.BodyPublishers.ofString(loginBody.toString()))
                            .header("Content-Type", "application/json")
                            .header("Accept", "application/json")
                            .header("X-UserType", "USER")
                            .header("X-SourceID", "WEB")
                            .header("X-ClientLocalIP", "127.0.0.1")
                            .header("X-ClientPublicIP", staticIp)
                            .header("X-MACAddress", "00:00:00:00:00:00")
                            .header("X-PrivateKey", apiKey)
                            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
                            .build();

                    HttpResponse<String> resp = proxyClient.sendOrder(loginReq);
                    if (resp.body() == null || resp.body().isBlank()) {
                        throw new RuntimeException("Empty response body from Angel One");
                    }

                    JSONObject respJson = new JSONObject(resp.body());
                    if (respJson.optBoolean("status", false)) {
                        JSONObject data = respJson.getJSONObject("data");
                        User loggedInUser = new User();
                        loggedInUser.setAccessToken(data.getString("jwtToken"));
                        loggedInUser.setFeedToken(data.getString("feedToken"));
                        loggedInUser.setRefreshToken(data.getString("refreshToken"));
                        loggedInUser.setUserId(clientID);

                        candidate.setAccessToken(loggedInUser.getAccessToken());
                        candidate.setUserId(clientID);

                        this.user = loggedInUser;
                        this.smartConnect = candidate;
                        this.sessionDate = LocalDate.now(IST);
                        this.lastFailureTime = 0;

                        logger.info("✅ Proxied Angel Login Successful on attempt {}", attempt);
                        return candidate;
                    } else {
                        logger.warn("⚠️ Login attempt {}/{} failed from broker: {}",
                                attempt, maxRetry, respJson.optString("message"));
                    }
                } catch (Exception ex) {
                    logger.warn("⚠️ Login attempt {}/{} failed: {} ({})",
                            attempt, maxRetry, ex.getMessage(), ex.getClass().getSimpleName());
                }

                if (attempt < maxRetry) {
                    Thread.sleep(waitTime);
                    waitTime = Math.min(waitTime * 2, 5000);
                }
            }

            this.smartConnect = null;
            this.user = null;
            this.sessionDate = null;
            this.lastFailureTime = System.currentTimeMillis();
            throw new RuntimeException("Angel session generation failed after " + maxRetry + " attempts.");

        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Angel login interrupted", ie);
        } finally {
            if (acquired) {
                loginLock.unlock();
            }
        }
    }

    public void forceReLogin() {
        logger.warn("Forcing Angel re-login...");
        boolean acquired = false;
        try {
            acquired = loginLock.tryLock(5, TimeUnit.SECONDS);
            if (!acquired) {
                throw new RuntimeException("Angel login already in progress");
            }
            this.smartConnect = null;
            this.user = null;
            this.sessionDate = null;
            this.lastFailureTime = 0;
            Thread.sleep(1000);
            signIn();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Angel re-login interrupted", ie);
        } finally {
            if (acquired) {
                loginLock.unlock();
            }
        }
    }

    private boolean isSessionValid() {
        return this.smartConnect != null
                && this.user != null
                && LocalDate.now(IST).equals(this.sessionDate);
    }

    public String getFeedToken() {
        if (!isSessionValid()) {
            signIn();
        }
        User u = this.user;
        if (u == null) {
            throw new IllegalStateException("Angel user session is unavailable");
        }
        return u.getFeedToken();
    }

    public SmartConnect getSmartConnect() {
        if (!isSessionValid()) {
            return signIn();
        }
        return this.smartConnect;
    }

    public String getAccessToken() {
        if (!isSessionValid()) {
            signIn();
        }
        User u = this.user;
        if (u == null) {
            throw new IllegalStateException("Angel user session is unavailable");
        }
        return u.getAccessToken();
    }

    public String getApiKey() {
        return apiKey;
    }
}
