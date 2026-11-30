/*
 * Copyright © 2015 The Gravitee team (http://gravitee.io)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.gravitee.elasticsearch.client.http;

import static java.lang.String.format;
import static java.util.stream.Collectors.toList;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.gravitee.common.http.HttpHeaders;
import io.gravitee.common.http.HttpStatusCode;
import io.gravitee.common.http.MediaType;
import io.gravitee.elasticsearch.client.Client;
import io.gravitee.elasticsearch.config.ElasticsearchClient;
import io.gravitee.elasticsearch.config.Endpoint;
import io.gravitee.elasticsearch.exception.ElasticsearchException;
import io.gravitee.elasticsearch.model.CountResponse;
import io.gravitee.elasticsearch.model.Health;
import io.gravitee.elasticsearch.model.Response;
import io.gravitee.elasticsearch.model.SearchResponse;
import io.gravitee.elasticsearch.model.bulk.BulkResponse;
import io.gravitee.elasticsearch.version.ElasticsearchInfo;
import io.reactivex.rxjava3.core.*;
import io.reactivex.rxjava3.functions.Function;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.net.ProxyOptions;
import io.vertx.core.net.ProxyType;
import io.vertx.core.net.TrustOptions;
import io.vertx.ext.web.client.WebClientOptions;
import io.vertx.ext.web.client.impl.WebClientInternal;
import io.vertx.rxjava3.core.Vertx;
import io.vertx.rxjava3.ext.web.client.WebClient;
import jakarta.annotation.PostConstruct;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.util.StringUtils;

/**
 * @author David BRASSELY (david.brassely at graviteesource.com)
 * @author Nicolas GERAUD (nicolas.geraud at graviteesource.com)
 * @author GraviteeSource Team
 */
public class HttpClient implements Client {

    /**
     * Logger.
     */
    private final Logger logger = LoggerFactory.getLogger(HttpClient.class);

    private static final String HTTPS_SCHEME = "https";
    private static final String CONTENT_TYPE = MediaType.APPLICATION_JSON + ";charset=UTF-8";

    private static String URL_ROOT;
    private static String URL_STATE_CLUSTER;
    private static String URL_BULK;
    private static String URL_TEMPLATE;
    private static String URL_INDEX_TEMPLATE;
    private static String URL_INGEST;
    private static String URL_SEARCH;
    private static String URL_COUNT;
    private static String URL_ALIAS;
    private static String URL_DATA_STREAM;
    private static String URL_FIELD_MAPPING;
    private String urlFieldCaps;

    @Autowired
    private Vertx vertx;

    @Value("${reporters.elasticsearch.enabled:true}")
    private boolean enabled;

    /**
     * Configuration of Elasticsearch (cluster name, addresses, ...)
     */
    private HttpClientConfiguration configuration;

    private static final ElasticsearchInfo DUMMY_INFO = new ElasticsearchInfo();

    /**
     * HTTP clients.
     */
    private List<ElasticsearchClient> httpClients;

    /**
     * Authorization header if Elasticsearch is protected.
     */
    private String authorizationHeader;

    private final ObjectMapper mapper = new ObjectMapper();

    private final AtomicInteger counter = new AtomicInteger(0);

    public HttpClient() {
        this(new HttpClientConfiguration());
    }

    public HttpClient(final HttpClientConfiguration configuration) {
        this.configuration = configuration;
    }

    @PostConstruct
    public void initialize() {
        if (enabled) {
            // Read configuration to authenticate calls to Elasticsearch (API key or basic authentication)
            this.authorizationHeader = resolveAuthorizationHeader();

            final TrustOptions trustOptions = resolveTrustOptions();

            final List<Endpoint> endpoints = configuration.getEndpoints();
            if (!endpoints.isEmpty()) {
                httpClients = new ArrayList<>(endpoints.size());
                initializePaths(URI.create(endpoints.get(0).getUrl()));
                endpoints.forEach(endpoint -> {
                    final URI elasticEdpt = URI.create(endpoint.getUrl());
                    String host = elasticEdpt.getHost();
                    int port = elasticEdpt.getPort();
                    if (host == null && elasticEdpt.getAuthority() != null) {
                        String authority = elasticEdpt.getAuthority();
                        int colonIdx = authority.lastIndexOf(':');
                        if (colonIdx > 0) {
                            host = authority.substring(0, colonIdx);
                            try {
                                port = Integer.parseInt(authority.substring(colonIdx + 1));
                            } catch (NumberFormatException e) {
                                logger.warn("Malformed port in Elasticsearch endpoint URL '{}'; using scheme default", endpoint.getUrl());
                            }
                        } else {
                            host = authority;
                        }
                    }

                    int schemeDefaultPort = HTTPS_SCHEME.equalsIgnoreCase(elasticEdpt.getScheme()) ? 443 : 80;
                    int defaultPort = port != -1 ? port : schemeDefaultPort;
                    WebClientOptions options = new WebClientOptions().setDefaultHost(host).setDefaultPort(defaultPort);

                    if (HTTPS_SCHEME.equalsIgnoreCase(elasticEdpt.getScheme())) {
                        options.setSsl(true).setTrustAll(configuration.isTrustAll());
                        if (trustOptions != null) {
                            options.setTrustOptions(trustOptions);
                        }

                        if (this.configuration.getSslConfig() != null) {
                            options.setKeyCertOptions(this.configuration.getSslConfig().getVertxWebClientSslKeystoreOptions());
                        }
                    }

                    if (configuration.isProxyConfigured()) {
                        ProxyOptions proxyOptions = new ProxyOptions();
                        proxyOptions.setType(ProxyType.valueOf(configuration.getProxyType()));
                        if (HTTPS_SCHEME.equalsIgnoreCase(elasticEdpt.getScheme())) {
                            proxyOptions.setHost(configuration.getProxyHttpsHost());
                            proxyOptions.setPort(configuration.getProxyHttpsPort());
                            proxyOptions.setUsername(configuration.getProxyHttpsUsername());
                            proxyOptions.setPassword(configuration.getProxyHttpsPassword());
                        } else {
                            proxyOptions.setHost(configuration.getProxyHttpHost());
                            proxyOptions.setPort(configuration.getProxyHttpPort());
                            proxyOptions.setUsername(configuration.getProxyHttpUsername());
                            proxyOptions.setPassword(configuration.getProxyHttpPassword());
                        }
                        options.setProxyOptions(proxyOptions);
                    }

                    final WebClient httpClient = WebClient.create(vertx, options);

                    ((WebClientInternal) httpClient.getDelegate()).addInterceptor(context -> {
                        context
                            .request()
                            .timeout(configuration.getRequestTimeout())
                            .putHeader(HttpHeaders.ACCEPT, CONTENT_TYPE)
                            .putHeader(HttpHeaders.ACCEPT_CHARSET, StandardCharsets.UTF_8.name());

                        // API key or basic authentication
                        if (authorizationHeader != null) {
                            context.request().putHeader(HttpHeaders.AUTHORIZATION, authorizationHeader);
                        }

                        context.next();
                    });

                    final ElasticsearchClient client = new ElasticsearchClient(httpClient);
                    httpClients.add(client);

                    // Health check
                    Observable.interval(5, TimeUnit.SECONDS)
                        .flatMapSingle(
                            (Function<Long, SingleSource<ElasticsearchInfo>>) aLong -> getInfo(client).onErrorReturnItem(DUMMY_INFO)
                        )
                        .subscribe(info -> client.setAvailable(!info.equals(DUMMY_INFO)));
                });
            }
        }
    }

    private void initializePaths(URI uri) {
        String urlPrefix = uri.getPath().replaceAll("/$", "");

        URL_ROOT = urlPrefix + "/";
        URL_STATE_CLUSTER = urlPrefix + "/_cluster/health";
        URL_BULK = urlPrefix + "/_bulk";
        URL_TEMPLATE = urlPrefix + "/_template";
        URL_INDEX_TEMPLATE = urlPrefix + "/_index_template";
        URL_INGEST = urlPrefix + "/_ingest/pipeline";
        URL_SEARCH = urlPrefix + "/_search?ignore_unavailable=true";
        URL_COUNT = urlPrefix + "/_count?ignore_unavailable=true";
        URL_ALIAS = urlPrefix + "/_alias";
        URL_DATA_STREAM = urlPrefix + "/_data_stream";
        URL_FIELD_MAPPING = urlPrefix + "/_mapping/field/";
        urlFieldCaps = urlPrefix + "/_field_caps?ignore_unavailable=true&fields=";
    }

    private List<ElasticsearchClient> clients() {
        return httpClients.stream().filter(ElasticsearchClient::isAvailable).collect(toList());
    }

    private ElasticsearchClient nextClient() {
        final List<ElasticsearchClient> clients = clients();
        int size = clients.size();
        if (size == 0) {
            throw new IllegalStateException("No endpoint available");
        }
        return clients.get(Math.abs(counter.getAndIncrement() % size));
    }

    private Single<ElasticsearchInfo> getInfo(final ElasticsearchClient client) throws ElasticsearchException {
        return client
            .getClient()
            .get(URL_ROOT)
            .rxSend()
            .doOnError(throwable -> logger.error("Unable to get a connection to Elasticsearch: {}", throwable.getMessage()))
            .map(response -> {
                if (response.statusCode() == HttpStatusCode.OK_200) {
                    return mapper.readValue(response.bodyAsString(), ElasticsearchInfo.class);
                }

                throw new ElasticsearchException(
                    "Unable to retrieve Elasticsearch information: status[" +
                        response.statusCode() +
                        "] payload: [" +
                        response.bodyAsString() +
                        "]",
                    response.statusCode()
                );
            });
    }

    @Override
    public Single<ElasticsearchInfo> getInfo() throws ElasticsearchException {
        return Single.defer(() -> getInfo(nextClient()));
    }

    /**
     * Get the cluster health
     *
     * @return the cluster health
     * @throws ElasticsearchException error occurs during ES call
     */
    @Override
    public Single<Health> getClusterHealth() {
        return Single.defer(() -> {
            ElasticsearchClient client = nextClient();
            return client
                .getClient()
                .get(URL_STATE_CLUSTER)
                .rxSend()
                .map(response -> mapper.readValue(response.bodyAsString(), Health.class));
        });
    }

    @Override
    public Single<List<String>> getFieldTypes(String indexName, String fieldName) {
        return Single.defer(() -> {
            ElasticsearchClient client = nextClient();
            return client
                .getClient()
                .get("/" + indexName + URL_FIELD_MAPPING + fieldName)
                .rxSend()
                .map(response -> {
                    JsonNode rootNode = mapper.readTree(response.bodyAsString());
                    return rootNode.findValuesAsText("type");
                });
        });
    }

    @Override
    public Single<Map<String, Set<String>>> getFieldCapabilities(String indexes, String fields) {
        final String url = "/" + indexes + urlFieldCaps + URLEncoder.encode(fields, StandardCharsets.UTF_8);
        return Single.defer(() -> {
            ElasticsearchClient client = nextClient();
            return client
                .getClient()
                .get(url)
                .rxSend()
                .map(response -> {
                    if (response.statusCode() != HttpStatusCode.OK_200) {
                        logger.error(
                            "Unable to get field capabilities: url[{}] status[{}] response[{}]",
                            url,
                            response.statusCode(),
                            response.body()
                        );
                        throw new ElasticsearchException("Unable to get field capabilities", response.statusCode());
                    }
                    return typesByField(mapper.readTree(response.bodyAsString()));
                });
        });
    }

    private static Map<String, Set<String>> typesByField(JsonNode fieldCaps) {
        final JsonNode fields = fieldCaps.path("fields");
        if (!fields.isObject()) {
            throw new ElasticsearchException("Unexpected field capabilities body");
        }
        final Map<String, Set<String>> typesByField = new LinkedHashMap<>();
        fields
            .fieldNames()
            .forEachRemaining(field -> {
                final Set<String> types = new LinkedHashSet<>();
                fields.get(field).fieldNames().forEachRemaining(types::add);
                typesByField.put(field, types);
            });
        return typesByField;
    }

    @Override
    public Single<BulkResponse> bulk(final Buffer data, boolean forceRefresh) {
        String bulkURL = URL_BULK;
        if (forceRefresh) {
            bulkURL += "?refresh=true";
        }
        final String url = bulkURL;
        return Single.defer(() -> {
            ElasticsearchClient client = nextClient();
            return client
                .getClient()
                .post(url)
                .putHeader(HttpHeaders.CONTENT_TYPE, "application/x-ndjson")
                .rxSendBuffer(data)
                .doOnError(throwable -> logger.error("Unable to send bulk data to Elasticsearch: {}", throwable.getMessage()))
                .map(response -> {
                    if (response.statusCode() != HttpStatusCode.OK_200) {
                        logger.error("Unable to send bulk index data: status[{}] response[{}]", response.statusCode(), response.body());
                        throw new ElasticsearchException("Unable to send bulk data");
                    }

                    BulkResponse bulkResponse = mapper.readValue(response.bodyAsString(), BulkResponse.class);
                    if (bulkResponse.getErrors()) {
                        bulkResponse
                            .getItems()
                            .stream()
                            .filter(bulkItemResponse -> bulkItemResponse.getIndex().getError() != null)
                            .forEach(bulkItemResponse ->
                                logger.error(
                                    "An error occurs while indexing data into ES: indice[{}] error[{}]",
                                    bulkItemResponse.getIndex().getIndexName(),
                                    bulkItemResponse.getIndex().getError().getReason()
                                )
                            );
                    }

                    return bulkResponse;
                });
        });
    }

    @Override
    public Completable putTemplate(String templateName, String template) {
        return Completable.defer(() -> {
            ElasticsearchClient client = nextClient();
            return client
                .getClient()
                .put(URL_TEMPLATE + '/' + templateName)
                .putHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON)
                .rxSendBuffer(Buffer.buffer(template))
                .doOnError(throwable -> logger.error("Unable to put a template to Elasticsearch: {}", throwable.getMessage()))
                .flatMapCompletable(response -> {
                    if (response.statusCode() != HttpStatusCode.OK_200) {
                        logger.error(
                            "Unable to put template mapping: status[{}] template[{}] response[{}]",
                            response.statusCode(),
                            template,
                            response.body()
                        );
                        return Completable.error(
                            new ElasticsearchException(
                                format(
                                    "Unable to put template mapping '%s': status[%s] response[%s]",
                                    templateName,
                                    response.statusCode(),
                                    response.body()
                                ),
                                response.statusCode()
                            )
                        );
                    }

                    return Completable.complete();
                });
        });
    }

    @Override
    public Completable putIndexTemplate(String templateName, String template) {
        return Completable.defer(() -> {
            ElasticsearchClient client = nextClient();
            return client
                .getClient()
                .put(URL_INDEX_TEMPLATE + '/' + templateName)
                .putHeader(io.vertx.core.http.HttpHeaders.CONTENT_TYPE.toString(), MediaType.APPLICATION_JSON)
                .rxSendBuffer(Buffer.buffer(template))
                .doOnError(throwable -> logger.error("Unable to put an index template to Elasticsearch: {}", throwable.getMessage()))
                .flatMapCompletable(response -> {
                    if (response.statusCode() != HttpStatusCode.OK_200) {
                        logger.error(
                            "Unable to put index template mapping: status[{}] template[{}] response[{}]",
                            response.statusCode(),
                            template,
                            response.body()
                        );
                        return Completable.error(
                            new ElasticsearchException(
                                format(
                                    "Unable to put index template mapping '%s': status[%s] response[%s]",
                                    templateName,
                                    response.statusCode(),
                                    response.body()
                                ),
                                response.statusCode()
                            )
                        );
                    }

                    return Completable.complete();
                });
        });
    }

    @Override
    public Maybe<JsonNode> getIndexTemplate(String templateName) {
        return getOrEmptyWhenNotFound(URL_INDEX_TEMPLATE + '/' + templateName, "index template", templateName).map(body ->
            body.path("index_templates").path(0).path("index_template")
        );
    }

    @Override
    public Maybe<JsonNode> getDataStreamLifecycle(String dataStreamName) {
        return getOrEmptyWhenNotFound(URL_DATA_STREAM + '/' + dataStreamName + "/_lifecycle", "data stream lifecycle", dataStreamName)
            .map(body -> body.path("data_streams").path(0).path("lifecycle"))
            .filter(lifecycle -> !lifecycle.isMissingNode());
    }

    @Override
    public Completable putDataStreamLifecycle(String dataStreamName, String lifecycle) {
        return Completable.defer(() ->
            nextClient()
                .getClient()
                .put(URL_DATA_STREAM + '/' + dataStreamName + "/_lifecycle")
                .putHeader(io.vertx.core.http.HttpHeaders.CONTENT_TYPE.toString(), MediaType.APPLICATION_JSON)
                .rxSendBuffer(Buffer.buffer(lifecycle))
                .doOnError(throwable -> logger.error("Unable to put a data stream lifecycle to Elasticsearch: {}", throwable.getMessage()))
                .flatMapCompletable(response -> {
                    if (response.statusCode() != HttpStatusCode.OK_200) {
                        return Completable.error(
                            new ElasticsearchException(
                                format(
                                    "Unable to put the data stream lifecycle '%s': status[%s] response[%s]",
                                    dataStreamName,
                                    response.statusCode(),
                                    response.bodyAsString()
                                ),
                                response.statusCode()
                            )
                        );
                    }
                    return Completable.complete();
                })
        );
    }

    private Maybe<JsonNode> getOrEmptyWhenNotFound(String url, String resource, String name) {
        return Maybe.defer(() ->
            nextClient()
                .getClient()
                .get(url)
                .rxSend()
                .doOnError(throwable -> logger.error("Unable to get a connection to Elasticsearch: {}", throwable.getMessage()))
                .flatMapMaybe(response -> {
                    if (response.statusCode() == HttpStatusCode.OK_200) {
                        return Maybe.just(mapper.readTree(response.bodyAsString()));
                    }
                    if (response.statusCode() == HttpStatusCode.NOT_FOUND_404) {
                        return Maybe.empty();
                    }
                    return Maybe.error(
                        new ElasticsearchException(
                            format(
                                "Unable to get the %s '%s': status[%s] response[%s]",
                                resource,
                                name,
                                response.statusCode(),
                                response.bodyAsString()
                            ),
                            response.statusCode()
                        )
                    );
                })
        );
    }

    @Override
    public Maybe<JsonNode> getAlias(String aliasName) {
        return Maybe.defer(() -> {
            ElasticsearchClient client = nextClient();
            return client
                .getClient()
                .get(URL_ALIAS + '/' + aliasName)
                .rxSend()
                .doOnError(throwable -> logger.error("Unable to get a connection to Elasticsearch: {}", throwable.getMessage()))
                .flatMapMaybe(response -> {
                    if (response.statusCode() == HttpStatusCode.OK_200) {
                        return Maybe.just(mapper.readTree(response.bodyAsString()));
                    }
                    if (response.statusCode() == HttpStatusCode.NOT_FOUND_404) {
                        logger.debug("Alias [{}] not found", aliasName);
                        return Maybe.empty();
                    }
                    return Maybe.error(
                        new ElasticsearchException(
                            format(
                                "Unable to get the alias '%s': status[%s] response[%s]",
                                aliasName,
                                response.statusCode(),
                                response.bodyAsString()
                            ),
                            response.statusCode()
                        )
                    );
                });
        });
    }

    @Override
    public Completable createIndexWithAlias(String indexName, String template) {
        return Completable.defer(() -> {
            ElasticsearchClient client = nextClient();
            return client
                .getClient()
                .put(URL_ROOT + indexName)
                .putHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON)
                .rxSendBuffer(Buffer.buffer(template))
                .flatMapCompletable(response -> {
                    if (response.statusCode() != HttpStatusCode.OK_200) {
                        logger.error(
                            "Unable to create index and alias: status[{}] template[{}] response[{}]",
                            response.statusCode(),
                            template,
                            response.body()
                        );
                        return Completable.error(
                            new ElasticsearchException(
                                format(
                                    "Unable to create index and alias '%s': status[%s] response[%s]",
                                    indexName,
                                    response.statusCode(),
                                    response.body()
                                ),
                                response.statusCode()
                            )
                        );
                    }

                    return Completable.complete();
                });
        });
    }

    /**
     * Perform an HTTP count query
     * @param indexes indexes names. If null count on all indexes
     * @param type document type separated by comma. If null count on all types
     * @param query json body query
     * @return elasticsearch response
     */
    public Single<CountResponse> count(final String indexes, final String type, final String query) {
        // index can be null _count on all index
        final StringBuilder url = new StringBuilder().append('/').append(indexes);

        if (type != null) {
            url.append('/').append(type);
        }

        url.append(URL_COUNT);
        String countUrl = url.toString();
        return Single.defer(() -> {
            ElasticsearchClient client = nextClient();
            return client
                .getClient()
                .post(countUrl)
                .putHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON)
                .rxSendBuffer(Buffer.buffer(query))
                .map(response -> {
                    if (response.statusCode() != HttpStatusCode.OK_200) {
                        logger.error(
                            "Unable to count: url[{}] status[{}] query[{}] response[{}]",
                            countUrl,
                            response.statusCode(),
                            query,
                            response.body()
                        );
                        throw new ElasticsearchException("Unable to count");
                    }

                    return mapper.readValue(response.bodyAsString(), CountResponse.class);
                });
        });
    }

    /**
     * Perform an HTTP search query
     * @param indexes indexes names. If null search on all indexes
     * @param type document type separated by comma. If null search on all types
     * @param query json body query
     * @return elasticsearch response
     */
    public Single<SearchResponse> search(final String indexes, final String type, final String query) {
        // index can be null _search on all index
        final StringBuilder url = new StringBuilder().append('/').append(indexes);

        if (type != null) {
            url.append('/').append(type);
        }

        url.append(URL_SEARCH);
        String searchUrl = url.toString();
        return Single.defer(() -> {
            ElasticsearchClient client = nextClient();
            return client
                .getClient()
                .post(searchUrl)
                .putHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON)
                .rxSendBuffer(Buffer.buffer(query))
                .map(response -> {
                    if (response.statusCode() != HttpStatusCode.OK_200) {
                        logger.error(
                            "Unable to search: url[{}] status[{}] query[{}] response[{}]",
                            searchUrl,
                            response.statusCode(),
                            query,
                            response.body()
                        );
                        throw new ElasticsearchException("Unable to search");
                    }

                    return mapper.readValue(response.bodyAsString(), SearchResponse.class);
                });
        });
    }

    /**
     * Perform an HTTP count query
     * @param url URL to call
     * @param query json body query
     * @return elasticsearch response
     */
    public Single<Response> count(final String url, final String query) {
        return Single.defer(() -> {
            ElasticsearchClient client = nextClient();
            return client
                .getClient()
                .post(url)
                .putHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON)
                .rxSendBuffer(Buffer.buffer(query))
                .map(response -> {
                    if (response.statusCode() != HttpStatusCode.OK_200) {
                        logger.error(
                            "Unable to count: url[{}] status[{}] query[{}] response[{}]",
                            url,
                            response.statusCode(),
                            query,
                            response.body()
                        );
                        throw new ElasticsearchException("Unable to count");
                    }

                    return mapper.readValue(response.bodyAsString(), CountResponse.class);
                });
        });
    }

    @Override
    public Completable putPipeline(String pipelineName, String pipeline) {
        return Completable.defer(() -> {
            ElasticsearchClient client = nextClient();
            return client
                .getClient()
                .put(URL_INGEST + '/' + pipelineName)
                .putHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON)
                .rxSendBuffer(Buffer.buffer(pipeline))
                .flatMapCompletable(response -> {
                    switch (response.statusCode()) {
                        case HttpStatusCode.OK_200:
                            return Completable.complete();
                        case HttpStatusCode.BAD_REQUEST_400:
                            logger.warn("Unable to create ES pipeline: {}", pipelineName);
                            break;
                        default:
                            logger.error(
                                "Unable to put pipeline: status[{}] pipeline[{}] response[{}]",
                                response.statusCode(),
                                pipeline,
                                response.body()
                            );
                            break;
                    }

                    return Completable.error(
                        new ElasticsearchException(
                            format(
                                "Unable to create ES pipeline '%s': status[%s] response[%s]",
                                pipelineName,
                                response.statusCode(),
                                response.body()
                            )
                        )
                    );
                });
        });
    }

    /**
     * Resolve the certificates trusted for {@code https} endpoints.
     *
     * @return the configured truststore, or {@code null} to rely on the JVM default one (or on trust-all)
     * @throws IllegalArgumentException when the truststore is invalid
     */
    private TrustOptions resolveTrustOptions() {
        final HttpClientTrustStoreConfiguration trustStoreConfig = configuration.getTrustStoreConfig();
        if (trustStoreConfig == null) {
            return null;
        }
        if (configuration.isTrustAll()) {
            logger.warn("An Elasticsearch truststore is configured but ignored: trust-all is enabled, so no certificate is verified");
        }
        return trustStoreConfig.getVertxWebClientTrustOptions();
    }

    /**
     * Resolve the Authorization header from the configuration: an API key, basic credentials, or nothing.
     *
     * @return the Authorization header value, or {@code null} when no authentication is configured
     * @throws IllegalArgumentException when both an API key and basic credentials are configured
     */
    private String resolveAuthorizationHeader() {
        final String apiKey = configuration.getApiKey();
        final boolean apiKeyConfigured = StringUtils.hasText(apiKey);

        if (apiKeyConfigured) {
            if (StringUtils.hasText(configuration.getUsername()) || StringUtils.hasText(configuration.getPassword())) {
                throw new IllegalArgumentException(
                    "Elasticsearch authentication is ambiguous: both an API key (apiKey) and basic credentials " +
                        "(username/password) are configured. Configure only one of them."
                );
            }
            return "ApiKey " + apiKey.trim();
        }

        // Basic authentication, unchanged: enabled as soon as a username is set
        if (configuration.getUsername() != null) {
            return initEncodedAuthorization(configuration.getUsername(), configuration.getPassword());
        }

        return null;
    }

    /**
     * Create the Basic HTTP auth
     *
     * @param username
     *            username
     * @param password
     *            password
     * @return Basic auth string
     */
    private String initEncodedAuthorization(final String username, final String password) {
        final String auth = username + ":" + password;
        final String encodedAuth = Base64.getEncoder().encodeToString(auth.getBytes(StandardCharsets.UTF_8));
        return "Basic " + encodedAuth;
    }

    public void setConfiguration(HttpClientConfiguration configuration) {
        this.configuration = configuration;
    }
}
