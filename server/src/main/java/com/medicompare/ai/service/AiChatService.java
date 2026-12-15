package com.medicompare.ai.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medicompare.entity.Hospital;
import com.medicompare.repository.HospitalRepository;
import io.github.cdimascio.dotenv.Dotenv;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.util.AbstractMap;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
public class AiChatService {

    private static final String OPENROUTER_URL =
            "https://openrouter.ai/api/v1/chat/completions";

    private static final String MODEL = "openrouter/free";
    private static final double SEARCH_RADIUS_KM = 50.0;

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final HospitalRepository hospitalRepository;

    public AiChatService(
            Dotenv dotenv,
            HospitalRepository hospitalRepository) {

        this.objectMapper = new ObjectMapper();
        this.hospitalRepository = hospitalRepository;

        String apiKey = System.getenv("OPENROUTER_API_KEY");

        if (apiKey == null || apiKey.isBlank()) {
            apiKey = dotenv.get("OPENROUTER_API_KEY");
        }

        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException(
                    "OPENROUTER_API_KEY is missing."
            );
        }

        this.restClient = RestClient.builder()
                .baseUrl(OPENROUTER_URL)
                .defaultHeader("Authorization", "Bearer " + apiKey)
                .defaultHeader(
                        "Content-Type",
                        MediaType.APPLICATION_JSON_VALUE
                )
                .build();
    }

    public String chat(String userMessage) {
        return chat(userMessage, null, null);
    }

    public String chat(
            String userMessage,
            Double latitude,
            Double longitude) {

        String hospitalContext = "";

        if (latitude != null && longitude != null
                && Double.isFinite(latitude)
                && Double.isFinite(longitude)
                && latitude >= -90 && latitude <= 90
                && longitude >= -180 && longitude <= 180) {

            hospitalContext = findNearbyHospitals(latitude, longitude);

        } else {
            hospitalContext =
                    "The user's location is not available. "
                    + "Do not claim to know their location. "
                    + "If they ask for nearby hospitals, ask them to "
                    + "enable location permission.";
        }

        String systemPrompt = """
                You are MediCompare AI, a helpful healthcare information assistant.

                RESPONSE STYLE:
                - Respond naturally, conversationally, and clearly.
                - Answer the user's question directly.
                - Keep answers concise unless more detail is requested.
                - Use Markdown when helpful.
                - Explain medical terms in simple language.

                HEALTHCARE SAFETY:
                - Provide general educational healthcare information only.
                - Never diagnose medical conditions.
                - Never prescribe medication or dosages.
                - Recommend emergency medical attention for emergency symptoms.
                - Encourage consultation with qualified healthcare professionals.

                NEARBY HOSPITAL SEARCH:
                - Use the hospital database context provided below.
                - Recommend only hospitals present in that context.
                - Never invent hospital names, addresses, phone numbers, ratings,
                  fees, or distances.
                - Mention approximate distance in kilometres.
                - If no hospitals are available, clearly explain that.
                - Do not claim that a hospital is open or available unless
                  that information is explicitly provided.

                HOSPITAL DATABASE CONTEXT:
                """ + hospitalContext + """

                IMPORTANT:
                - Be friendly, accurate, and professional.
                - Never fabricate healthcare or hospital information.
                """;

        Map<String, Object> systemMessage = new HashMap<>();
        systemMessage.put("role", "system");
        systemMessage.put("content", systemPrompt);

        Map<String, Object> userMessageMap = new HashMap<>();
        userMessageMap.put("role", "user");
        userMessageMap.put("content", userMessage);

        Map<String, Object> requestBody = new HashMap<>();
        requestBody.put("model", MODEL);
        requestBody.put(
                "messages",
                List.of(systemMessage, userMessageMap)
        );
        requestBody.put("max_completion_tokens", 1200);

        try {
            String response = restClient
                    .post()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(requestBody)
                    .retrieve()
                    .body(String.class);

            JsonNode root = objectMapper.readTree(response);

            JsonNode content = root.path("choices")
                    .path(0)
                    .path("message")
                    .path("content");

            if (content.isMissingNode() || content.isNull()) {
                throw new IllegalStateException(
                        "OpenRouter returned an unexpected response."
                );
            }

            return content.asText().trim();

        } catch (Exception exception) {
            System.err.println(
                    "OpenRouter AI request failed: "
                            + exception.getMessage()
            );

            throw new IllegalStateException(
                    "The AI assistant is temporarily unavailable."
            );
        }
    }

    private String findNearbyHospitals(
            double userLatitude,
            double userLongitude) {

        List<AbstractMap.SimpleEntry<Hospital, Double>> nearby =
                hospitalRepository.findAll().stream()
                        .filter(h -> h.getLatitude() != null
                                && h.getLongitude() != null)
                        .filter(h -> Double.isFinite(h.getLatitude())
                                && Double.isFinite(h.getLongitude())
                                && h.getLatitude() >= -90
                                && h.getLatitude() <= 90
                                && h.getLongitude() >= -180
                                && h.getLongitude() <= 180)
                        .map(h -> new AbstractMap.SimpleEntry<>(
                                h,
                                calculateDistance(
                                        userLatitude,
                                        userLongitude,
                                        h.getLatitude(),
                                        h.getLongitude()
                                )
                        ))
                        .filter(entry ->
                                entry.getValue() <= SEARCH_RADIUS_KM)
                        .sorted(Comparator.comparingDouble(
                                entry -> entry.getValue()))
                        .limit(10)
                        .toList();

        if (nearby.isEmpty()) {
            return "No hospitals with valid location coordinates "
                    + "were found within 50 km of the user. "
                    + "Do not invent hospital recommendations.";
        }

        StringBuilder context = new StringBuilder();

        context.append("Hospitals within 50 km of the user:\n");

        for (AbstractMap.SimpleEntry<Hospital, Double> entry : nearby) {

            Hospital hospital = entry.getKey();
            double distance = entry.getValue();

            context.append("\nHospital: ")
                    .append(hospital.getName());

            String location = hospital.getLocation();

            if (location == null || location.isBlank()) {
                location = hospital.getCity();

                if (hospital.getState() != null
                        && !hospital.getState().isBlank()) {
                    location += ", " + hospital.getState();
                }
            }

            if (location != null && !location.isBlank()) {
                context.append("\nLocation: ").append(location);
            }

            if (hospital.getHospitalType() != null
                    && !hospital.getHospitalType().isBlank()) {
                context.append("\nHospital Type: ")
                        .append(hospital.getHospitalType());
            }

            if (hospital.getAddress() != null
                    && !hospital.getAddress().isBlank()) {
                context.append("\nAddress: ")
                        .append(hospital.getAddress());
            }

            context.append("\nDistance: ")
                    .append(String.format("%.2f km", distance));

            if (hospital.getRating() != null) {
                context.append("\nRating: ")
                        .append(hospital.getRating());
            }

            if (hospital.getConsultationFee() != null) {
                context.append("\nConsultation Fee: ")
                        .append(hospital.getConsultationFee());
            }

            if (hospital.getPhoneNumber() != null
                    && !hospital.getPhoneNumber().isBlank()) {
                context.append("\nPhone: ")
                        .append(hospital.getPhoneNumber());
            }

            if (hospital.getDescription() != null
                    && !hospital.getDescription().isBlank()) {
                context.append("\nDescription: ")
                        .append(hospital.getDescription());
            }

            context.append("\n");
        }
        return context.toString();
    }

    private double calculateDistance(
            double lat1,
            double lon1,
            double lat2,
            double lon2) {

        double earthRadius = 6371.0;

        double latitudeDifference =
                Math.toRadians(lat2 - lat1);

        double longitudeDifference =
                Math.toRadians(lon2 - lon1);

        double a = Math.sin(latitudeDifference / 2)
                * Math.sin(latitudeDifference / 2)
                + Math.cos(Math.toRadians(lat1))
                * Math.cos(Math.toRadians(lat2))
                * Math.sin(longitudeDifference / 2)
                * Math.sin(longitudeDifference / 2);

        double c = 2 * Math.atan2(
                Math.sqrt(a),
                Math.sqrt(1 - a)
        );

        return earthRadius * c;
    }
}
