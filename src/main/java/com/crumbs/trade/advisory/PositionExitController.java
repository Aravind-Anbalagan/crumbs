package com.crumbs.trade.advisory;

import com.crumbs.trade.advisory.PositionExitService;
import com.crumbs.trade.advisory.PositionExitService.ClosePositionRequest;
import com.crumbs.trade.advisory.PositionExitService.DepthPreviewResponse;
import com.crumbs.trade.advisory.PositionExitService.ExitJobState;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.NoSuchElementException;

@RestController
@RequestMapping("/api/advisory/broker-monitor/exit")
@RequiredArgsConstructor
public class PositionExitController {

    private final PositionExitService exitService;

    public record ErrorResponse(String message) {}

    @GetMapping("/depth")
    public DepthPreviewResponse previewDepth(
            @RequestParam String broker,
            @RequestParam String exchange,
            @RequestParam String tradingsymbol,
            @RequestParam(required = false) String underlying,
            @RequestParam(required = false, defaultValue = "NRML") String product,
            @RequestParam(required = false) String symbolToken,
            @RequestParam(required = false) Double maxSlippagePct) {
        return exitService.previewDepth(
                broker, exchange, tradingsymbol, underlying, product, symbolToken, maxSlippagePct);
    }

    @PostMapping("/close")
    public ExitJobState startClose(@RequestBody ClosePositionRequest request) {
        return exitService.startClose(request);
    }

    @GetMapping("/jobs/active")
    public List<ExitJobState> activeJobs() {
        return exitService.getActiveAndRecentJobs();
    }

    @GetMapping("/jobs/{jobId}")
    public ExitJobState getJob(@PathVariable String jobId) {
        ExitJobState job = exitService.getJob(jobId);
        if (job == null) {
            throw new NoSuchElementException("Exit job not found: " + jobId);
        }
        return job;
    }

    @PostMapping("/jobs/{jobId}/cancel")
    public ExitJobState cancelJob(@PathVariable String jobId) {
        return exitService.requestCancel(jobId);
    }

    @PostMapping("/jobs/{jobId}/force-market")
    public ExitJobState forceMarket(@PathVariable String jobId) {
        return exitService.requestForceMarket(jobId);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ErrorResponse handleBadRequest(IllegalArgumentException ex) {
        return new ErrorResponse(ex.getMessage() != null ? ex.getMessage() : "Invalid exit request");
    }

    @ExceptionHandler(IllegalStateException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public ErrorResponse handleConflict(IllegalStateException ex) {
        return new ErrorResponse(ex.getMessage() != null ? ex.getMessage() : "Exit conflict");
    }

    @ExceptionHandler(NoSuchElementException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public ErrorResponse handleNotFound(NoSuchElementException ex) {
        return new ErrorResponse(ex.getMessage() != null ? ex.getMessage() : "Exit job not found");
    }
}
