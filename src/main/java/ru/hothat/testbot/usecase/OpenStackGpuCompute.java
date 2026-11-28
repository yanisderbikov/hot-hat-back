package ru.hothat.testbot.usecase;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * SCRUM-65: the few OpenStack calls needed to Unshelve/Shelve one Immers VM.
 *
 * <p>Keystone v3 password auth scoped to a single project, then Nova server
 * actions. The password and the issued token never reach a log or an error
 * message; only HTTP status codes and Nova's own short error text do.
 */
final class OpenStackGpuCompute implements NeuroGpuPowerManager.Compute {
    private static final Duration TIMEOUT=Duration.ofSeconds(20);
    private static final Duration TOKEN_MARGIN=Duration.ofMinutes(5);

    private final HttpClient http;
    private final ObjectMapper json;
    private final String authUrl;
    private final String userId;
    private final String projectId;
    private final String password;
    private final String serverName;
    private final String computeOverride;

    private String token;
    private Instant tokenExpires=Instant.EPOCH;
    private String computeUrl;
    private String serverId;

    OpenStackGpuCompute(HttpClient http,ObjectMapper json,String authUrl,String userId,
            String projectId,String password,String serverName,String serverId,
            String computeUrl) {
        this.http=http;
        this.json=json;
        this.authUrl=secureBase(authUrl,"OS_AUTH_URL");
        this.userId=userId;
        this.projectId=projectId;
        this.password=password;
        this.serverName=serverName;
        this.serverId=blank(serverId)?null:serverId.trim();
        this.computeOverride=blank(computeUrl)?null:secureBase(computeUrl,"NEURO_GPU_COMPUTE_URL");
    }

    @Override
    public synchronized NeuroGpuPowerManager.ServerState state() throws IOException {
        HttpResponse<String> response=call("GET","/servers/"+serverId(),null);
        if(response.statusCode()!=200)
            throw failure("server status",response);
        JsonNode server=json.readTree(response.body()).path("server");
        JsonNode task=server.path("OS-EXT-STS:task_state");
        return new NeuroGpuPowerManager.ServerState(server.path("status").asText(""),
                task.isTextual()?task.asText():"");
    }

    @Override
    public synchronized void unshelve() throws IOException { action("unshelve"); }

    @Override
    public synchronized void shelve() throws IOException { action("shelve"); }

    @Override
    public synchronized void start() throws IOException { action("os-start"); }

    private void action(String name) throws IOException {
        ObjectNode body=json.createObjectNode();
        body.putNull(name);
        HttpResponse<String> response=call("POST","/servers/"+serverId()+"/action",
                json.writeValueAsString(body));
        if(response.statusCode()!=202)
            throw failure(name,response);
    }

    private String serverId() throws IOException {
        if(serverId!=null)return serverId;
        String filter=URLEncoder.encode("^"+serverName+"$",StandardCharsets.UTF_8);
        HttpResponse<String> response=call("GET","/servers?name="+filter,null);
        if(response.statusCode()!=200)
            throw failure("server lookup",response);
        List<String> ids=new ArrayList<>();
        for(JsonNode server:json.readTree(response.body()).path("servers"))
            if(serverName.equals(server.path("name").asText()))
                ids.add(server.path("id").asText());
        // Never guess between two machines: a wrong Shelve would stop someone else's VM.
        if(ids.size()!=1 || !ids.get(0).matches("[0-9a-fA-F-]{32,36}"))
            throw new IOException("OpenStack: expected exactly one server named "+
                    serverName+", found "+ids.size());
        serverId=ids.get(0);
        return serverId;
    }

    /** One transparent re-login when Keystone has revoked or expired the token. */
    private HttpResponse<String> call(String method,String path,String body) throws IOException {
        HttpResponse<String> response=send(method,path,body);
        if(response.statusCode()==401) {
            token=null;
            response=send(method,path,body);
        }
        return response;
    }

    private HttpResponse<String> send(String method,String path,String body) throws IOException {
        if(token==null || Instant.now().isAfter(tokenExpires.minus(TOKEN_MARGIN)))
            authenticate();
        HttpRequest.Builder request=HttpRequest.newBuilder(URI.create(computeUrl+path))
                .timeout(TIMEOUT)
                .header("X-Auth-Token",token)
                .header("Accept","application/json");
        if(body==null)request.method(method,HttpRequest.BodyPublishers.noBody());
        else request.header("Content-Type","application/json")
                .method(method,HttpRequest.BodyPublishers.ofString(body));
        return exchange(request.build());
    }

    private void authenticate() throws IOException {
        ObjectNode root=json.createObjectNode();
        ObjectNode auth=root.putObject("auth");
        ObjectNode identity=auth.putObject("identity");
        identity.putArray("methods").add("password");
        ObjectNode user=identity.putObject("password").putObject("user");
        user.put("id",userId);
        user.put("password",password);
        auth.putObject("scope").putObject("project").put("id",projectId);
        HttpResponse<String> response=exchange(HttpRequest.newBuilder(
                        URI.create(authUrl+"/auth/tokens"))
                .timeout(TIMEOUT)
                .header("Content-Type","application/json")
                .header("Accept","application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(root)))
                .build());
        // The response body carries the service catalog only; still never echo it.
        if(response.statusCode()!=201)
            throw new IOException("OpenStack: login rejected, HTTP "+response.statusCode());
        String issued=response.headers().firstValue("X-Subject-Token").orElse("");
        if(issued.isBlank())
            throw new IOException("OpenStack: login returned no token");
        JsonNode body=json.readTree(response.body()).path("token");
        String compute=computeOverride!=null?computeOverride:catalogCompute(body);
        Instant expires;
        try {
            expires=Instant.parse(body.path("expires_at").asText());
        }catch(Exception unknown) {
            expires=Instant.now().plus(Duration.ofMinutes(30));
        }
        token=issued;
        tokenExpires=expires;
        computeUrl=compute;
    }

    private static String catalogCompute(JsonNode token) throws IOException {
        for(JsonNode service:token.path("catalog")) {
            if(!"compute".equals(service.path("type").asText()))continue;
            for(JsonNode endpoint:service.path("endpoints"))
                if("public".equals(endpoint.path("interface").asText()))
                    return secureBase(endpoint.path("url").asText(),"compute endpoint");
        }
        throw new IOException("OpenStack: no public compute endpoint in the catalog");
    }

    private HttpResponse<String> exchange(HttpRequest request) throws IOException {
        try {
            return http.send(request,HttpResponse.BodyHandlers.ofString());
        }catch(InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("OpenStack: request interrupted");
        }
    }

    private static IOException failure(String what,HttpResponse<String> response) {
        String body=response.body()==null?"":response.body().replaceAll("\\s+"," ").trim();
        if(body.length()>200)body=body.substring(0,200);
        return new IOException("OpenStack: "+what+" failed, HTTP "+
                response.statusCode()+(body.isEmpty()?"":" "+body));
    }

    /** The token must not travel in clear text; plain HTTP is for loopback tests only. */
    static String secureBase(String url,String label) {
        String trimmed=url==null?"":url.trim().replaceAll("/+$","");
        URI uri;
        try {
            uri=URI.create(trimmed);
        }catch(IllegalArgumentException invalid) {
            throw new IllegalArgumentException(label+" is not a valid URL");
        }
        String host=uri.getHost();
        boolean loopback="127.0.0.1".equals(host) || "localhost".equals(host);
        if(host==null || !("https".equals(uri.getScheme()) ||
                ("http".equals(uri.getScheme()) && loopback)))
            throw new IllegalArgumentException(label+" must be an https URL");
        return trimmed;
    }

    private static boolean blank(String value) { return value==null || value.isBlank(); }
}
