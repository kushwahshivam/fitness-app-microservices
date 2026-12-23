package com.fitness.userservice.service;

import com.fitness.userservice.dto.RegisterRequest;
import com.fitness.userservice.dto.UserResponse;
import com.fitness.userservice.model.User;
import com.fitness.userservice.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@RequiredArgsConstructor
public class UserService {

    private final UserRepository repository;

    @Transactional
    public UserResponse register(RegisterRequest request) {
        return repository.findByEmail(request.getEmail())
                .map(this::mapToResponse)
                .orElseGet(() -> {
                    User user = new User();
                    user.setEmail(request.getEmail());
                    user.setPassword(request.getPassword() != null ? request.getPassword() : "OAUTH2_MANAGED");
                    user.setKeycloakId(request.getKeycloakId());
                    user.setFirstName(request.getFirstName());
                    user.setLastName(request.getLastName());

                    User savedUser = repository.save(user);
                    log.info("Registered user with ID: {} and keycloakId: {}", savedUser.getId(), savedUser.getKeycloakId());
                    return mapToResponse(savedUser);
                });
    }

    @Transactional(readOnly = true)
    public UserResponse getUserProfile(String userIdentifier) {
        // Query by keycloakId first, fallback to internal database UUID
        User user = repository.findByKeycloakId(userIdentifier)
                .or(() -> repository.findById(userIdentifier))
                .orElseThrow(() -> new RuntimeException("User not found with identifier: " + userIdentifier));

        return mapToResponse(user);
    }

    @Transactional(readOnly = true)
    public boolean existsByKeycloakId(String keycloakId) {
        log.debug("Validating existence for keycloakId: {}", keycloakId);
        return repository.existsByKeycloakId(keycloakId);
    }

    private UserResponse mapToResponse(User user) {
        return UserResponse.builder()
                .id(user.getId())
                .keycloakId(user.getKeycloakId())
                .email(user.getEmail())
                .firstName(user.getFirstName())
                .lastName(user.getLastName())
                .createdAt(user.getCreatedAt())
                .updatedAt(user.getUpdatedAt())
                .build();
    }
}
