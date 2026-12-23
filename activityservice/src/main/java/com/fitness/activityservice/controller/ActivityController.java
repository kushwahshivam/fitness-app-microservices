package com.fitness.activityservice.controller;

import com.fitness.activityservice.dto.ActivityRequest;
import com.fitness.activityservice.dto.ActivityResponse;
import com.fitness.activityservice.service.ActivityService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/activities")
@RequiredArgsConstructor
public class ActivityController {

    private final ActivityService activityService;

    @PostMapping
    public ResponseEntity<ActivityResponse> trackActivity(
            @RequestHeader("X-User-ID") String authUserId,
            @Valid @RequestBody ActivityRequest request) {
        // Enforce authenticated identity
        request.setUserId(authUserId);
        return ResponseEntity.status(HttpStatus.CREATED).body(activityService.trackActivity(request));
    }

    @GetMapping
    public ResponseEntity<List<ActivityResponse>> getUserActivities(
            @RequestHeader("X-User-ID") String authUserId) {
        return ResponseEntity.ok(activityService.getUserActivities(authUserId));
    }

    @GetMapping("/{activityId}")
    public ResponseEntity<ActivityResponse> getUserActivityById(
            @RequestHeader("X-User-ID") String authUserId,
            @PathVariable String activityId) {
        return ResponseEntity.ok(activityService.getActivityByIdAndUser(activityId, authUserId));
    }
}
