package com.fitness.aiservice.controller;

import com.fitness.aiservice.model.Recommendation;
import com.fitness.aiservice.service.RecommendationService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RequiredArgsConstructor
@RestController
@RequestMapping("/api/recommendations")
public class RecommendationController {

    private final RecommendationService recommendationService;

    @GetMapping("/user")
    public ResponseEntity<List<Recommendation>> getUserRecommendations(
            @RequestHeader("X-User-ID") String authUserId) {
        return ResponseEntity.ok(recommendationService.getUserRecommendations(authUserId));
    }

    @GetMapping("/activity/{activityId}")
    public ResponseEntity<Recommendation> getActivityRecommendation(
            @RequestHeader("X-User-ID") String authUserId,
            @PathVariable String activityId) {
        return ResponseEntity.ok(recommendationService.getActivityRecommendationForUser(activityId, authUserId));
    }
}
