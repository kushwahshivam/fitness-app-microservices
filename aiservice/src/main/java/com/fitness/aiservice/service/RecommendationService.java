package com.fitness.aiservice.service;

import com.fitness.aiservice.model.Recommendation;
import com.fitness.aiservice.repository.RecommendationRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
@RequiredArgsConstructor
public class RecommendationService {
    private final RecommendationRepository recommendationRepository;

    public List<Recommendation> getUserRecommendations(String userId) {
        return recommendationRepository.findByUserId(userId);
    }

    public Recommendation getActivityRecommendationForUser(String activityId, String userId) {
        return recommendationRepository.findByActivityId(activityId)
                .filter(recommendation -> userId.equals(recommendation.getUserId()))
                .orElseThrow(() -> new RuntimeException("No recommendation found or access denied for activityId: " + activityId));
    }
}
