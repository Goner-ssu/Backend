package com.goner.backend.functions;

import com.goner.backend.AuthUtil;
import com.google.cloud.functions.HttpFunction;
import com.google.cloud.functions.HttpRequest;
import com.google.cloud.functions.HttpResponse;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.InputStreamReader;
import java.io.Reader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

import static com.goner.backend.ApiUtil.error;

public class PlaceSearchFunction implements HttpFunction {
    private static final String KAKAO_URL =
            "https://dapi.kakao.com/v2/local/search/keyword.json?size=10&query=";

    @Override
    public void service(HttpRequest request, HttpResponse response) throws Exception {
        response.setContentType("application/json; charset=utf-8");

        if (!"GET".equals(request.getMethod())) {
            error(response, 405, "method_not_allowed");
            return;
        }
        if (AuthUtil.verifyUid(request) == null) {
            error(response, 401, "unauthorized");
            return;
        }
        String query = request.getFirstQueryParameter("query").orElse("").trim();
        if (query.isEmpty() || query.length() > 50) {
            error(response, 400, "invalid_query");
            return;
        }
        // 키는 코드에 적지 않고 환경변수에서 읽음
        String key = System.getenv("KAKAO_REST_API_KEY");
        if (key == null) {
            error(response, 500, "server_config");
            return;
        }

        URL url = new URL(KAKAO_URL + URLEncoder.encode(query, StandardCharsets.UTF_8));
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestProperty("Authorization", "KakaoAK " + key);
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(5000);

        try {
            int status = conn.getResponseCode();
            if (status != 200) {
                System.err.println("kakao status: " + status);
                error(response, 502, "search_failed");
                return;
            }
            try (Reader reader = new InputStreamReader(
                    conn.getInputStream(), StandardCharsets.UTF_8)) {
                JsonObject kakao = JsonParser.parseReader(reader).getAsJsonObject();
                response.getWriter().write(toResult(kakao).toString());
            }
        } finally {
            conn.disconnect();
        }
    }

    // 카카오 응답에서 앱에 필요한 값만 골라 담음 (x는 경도, y는 위도)
    private static JsonObject toResult(JsonObject kakao) {
        JsonArray places = new JsonArray();
        for (JsonElement e : kakao.getAsJsonArray("documents")) {
            JsonObject doc = e.getAsJsonObject();

            JsonObject place = new JsonObject();
            place.addProperty("name", doc.get("place_name").getAsString());
            place.addProperty("address", doc.get("address_name").getAsString());
            place.addProperty("roadAddress", doc.get("road_address_name").getAsString());
            place.addProperty("lat", Double.parseDouble(doc.get("y").getAsString()));
            place.addProperty("lng", Double.parseDouble(doc.get("x").getAsString()));
            places.add(place);
        }
        JsonObject result = new JsonObject();
        result.add("places", places);
        return result;
    }
}