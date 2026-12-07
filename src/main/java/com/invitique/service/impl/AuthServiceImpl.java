package com.invitique.service.impl;

import com.invitique.domain.model.OtpVerification;
import com.invitique.domain.model.Role;
import com.invitique.domain.model.User;
import com.invitique.domain.repository.OtpVerificationRepository;
import com.invitique.domain.repository.UserRepository;
import com.invitique.dto.request.LoginRequest;
import com.invitique.dto.request.RegisterRequest;
import com.invitique.dto.response.AuthResponse;
import com.invitique.security.JwtTokenProvider;
import com.invitique.service.api.AuthService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Service
@RequiredArgsConstructor
public class AuthServiceImpl implements AuthService {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final int MAX_OTP_ATTEMPTS = 5;
    // In-memory guards (single Render instance). Move to the DB/Redis if the backend is ever scaled out.
    private static final Map<Object, Integer> OTP_FAILED_ATTEMPTS = new ConcurrentHashMap<>();
    private static final Map<String, LocalDateTime> OTP_LAST_SENT = new ConcurrentHashMap<>();

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenProvider jwtTokenProvider;
    private final AuthenticationManager authenticationManager;
    private final OtpVerificationRepository otpVerificationRepository;
    private final WhatsAppService whatsAppService;

    @Override
    @Transactional
    public AuthResponse register(RegisterRequest request) {
        if (userRepository.existsByEmail(request.getEmail())) {
            throw new RuntimeException("Email already registered");
        }

        User user = User.builder()
                .name(request.getName())
                .email(request.getEmail())
                .phoneNumber(request.getPhoneNumber())
                .passwordHash(passwordEncoder.encode(request.getPassword()))
                .provider(User.AuthProvider.LOCAL)
                .build();

        user.addRole(Role.USER);
        User savedUser = userRepository.save(user);

        String token = jwtTokenProvider.generateToken(savedUser.getId(), savedUser.getEmail());

        return AuthResponse.builder()
                .token(token)
                .userId(savedUser.getId().toString())
                .email(savedUser.getEmail())
                .name(savedUser.getName())
                .roles(savedUser.getRoles().stream().map(Enum::name).collect(java.util.stream.Collectors.toSet()))
                .build();
    }

    @Override
    public AuthResponse login(LoginRequest request) {
        Authentication authentication = authenticationManager.authenticate(
                new UsernamePasswordAuthenticationToken(request.getEmail(), request.getPassword())
        );

        User user = userRepository.findByEmail(request.getEmail())
                .orElseThrow(() -> new RuntimeException("User not found"));

        String token = jwtTokenProvider.generateToken(user.getId(), user.getEmail());

        return AuthResponse.builder()
                .token(token)
                .userId(user.getId().toString())
                .email(user.getEmail())
                .name(user.getName())
                .roles(user.getRoles().stream().map(Enum::name).collect(java.util.stream.Collectors.toSet()))
                .build();
    }

    @Override
    @Transactional
    public void sendOtp(String phoneNumber) {
        LocalDateTime now = LocalDateTime.now();

        // Throttle: at most one OTP per phone number every 30 seconds.
        LocalDateTime lastSent = OTP_LAST_SENT.get(phoneNumber);
        if (lastSent != null && lastSent.isAfter(now.minusSeconds(30))) {
            throw new RuntimeException("Please wait a few seconds before requesting another code");
        }
        OTP_LAST_SENT.put(phoneNumber, now);

        // Generate a 6-digit code with a cryptographically secure RNG
        String code = String.format("%06d", SECURE_RANDOM.nextInt(1000000));
        
        OtpVerification otpVerification = OtpVerification.builder()
                .phoneNumber(phoneNumber)
                .code(code)
                .expiryTime(now.plusMinutes(5))
                .verified(false)
                .build();
                
        otpVerificationRepository.save(otpVerification);
        
        // Send OTP via WhatsApp
        whatsAppService.sendOtp(phoneNumber, code);
    }

    @Override
    @Transactional
    public AuthResponse verifyOtp(String phoneNumber, String code) {
        LocalDateTime now = LocalDateTime.now();
        
        OtpVerification otpVerification = otpVerificationRepository
                .findFirstByPhoneNumberAndVerifiedFalseAndExpiryTimeAfterOrderByCreatedAtDesc(phoneNumber, now)
                .orElseThrow(() -> new RuntimeException("Invalid or expired OTP"));

        // Brute-force guard: an OTP is dead after MAX_OTP_ATTEMPTS wrong guesses.
        Object otpKey = otpVerification.getId() != null ? otpVerification.getId() : phoneNumber;
        int attempts = OTP_FAILED_ATTEMPTS.getOrDefault(otpKey, 0);
        if (attempts >= MAX_OTP_ATTEMPTS) {
            throw new RuntimeException("Too many attempts. Please request a new code");
        }

        if (code == null || !java.security.MessageDigest.isEqual(
                otpVerification.getCode().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                code.trim().getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
            OTP_FAILED_ATTEMPTS.put(otpKey, attempts + 1);
            throw new RuntimeException("Invalid verification code");
        }
        OTP_FAILED_ATTEMPTS.remove(otpKey);

        otpVerification.setVerified(true);
        otpVerificationRepository.save(otpVerification);

        // Find or create customer user
        User user = userRepository.findByPhoneNumber(phoneNumber).orElseGet(() -> {
            User newUser = User.builder()
                    .name(phoneNumber)
                    .phoneNumber(phoneNumber)
                    .provider(User.AuthProvider.LOCAL)
                    .build();
            newUser.addRole(Role.USER);
            return userRepository.save(newUser);
        });

        // Generate token (using phoneNumber as subject/email since email is null)
        String token = jwtTokenProvider.generateToken(user.getId(), user.getPhoneNumber());

        return AuthResponse.builder()
                .token(token)
                .userId(user.getId().toString())
                .email(user.getPhoneNumber())
                .name(user.getName())
                .roles(user.getRoles().stream().map(Enum::name).collect(java.util.stream.Collectors.toSet()))
                .build();
    }
}
