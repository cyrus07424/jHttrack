package crawlers;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.nio.charset.IllegalCharsetNameException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.UnsupportedCharsetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

import constants.Configurations;
import dtos.AuthScope;
import dtos.BasicCredentials;
import dtos.CrawlResult;
import dtos.CrawlTask;
import prompters.CredentialPrompter;
import prompters.DefaultCredentialPrompter;
import utils.CrawlUtils;

/**
 * Simple crawler that mirrors a site without altering server responses.
 *
 * <p>HTTP transport uses {@link HttpClient} with HTTP/2. The previous
 * Jsoup-based transport (HttpURLConnection) only speaks HTTP/1.1, and
 * Cloudflare-fronted sites such as booth.pm answer HTTP/1.1 clients with
 * a 403 managed challenge ("Just a moment...") regardless of headers.
 * Jsoup is still used for HTML parsing only.</p>
 *
 * @author cyrus
 */
public class Crawler {

	/**
	 * Starting URI.
	 */
	private final URI startUri;

	/**
	 * Output root directory.
	 */
	private final Path outputRoot;

	/**
	 * Maximum crawl depth.
	 */
	private final int maxDepth;

	/**
	 * Whether to crawl only the same host.
	 */
	private final boolean sameHostOnly;

	/**
	 * User-Agent string.
	 */
	private final String userAgent;

	/**
	 * Timeout in milliseconds.
	 */
	private final int timeoutMillis;

	/**
	 * Whether to overwrite existing files.
	 */
	private final boolean overwrite;

	/**
	 * Credential prompter used when a server asks for authentication.
	 */
	private final CredentialPrompter credentialPrompter;

	/**
	 * Shared HTTP client (HTTP/2 preferred).
	 */
	private final HttpClient httpClient;

	/**
	 * Cached Basic auth headers by scope (host/port + optional realm).
	 */
	private final Map<AuthScope, String> basicAuthCache = new HashMap<>();

	/**
	 * Set of visited URIs.
	 */
	private final Set<URI> visited = new HashSet<>();

	/**
	 * リダイレクトを手動で辿る際の最大ホップ数.
	 */
	private static final int MAX_REDIRECTS = 10;

	/**
	 * 本文受信の期限切れ時にストリームを閉じるためのウォッチドッグ.
	 */
	private static final java.util.concurrent.ScheduledExecutorService BODY_WATCHDOG =
			java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
				Thread t = new Thread(r, "jhttrack-body-watchdog");
				t.setDaemon(true);
				return t;
			});

	/**
	 * 1レスポンスあたりのボディ最大サイズ（バイト）.
	 *
	 * <p>巨大なメディア等でヒープを使い切らないための上限です。超過した場合は
	 * 取得失敗として扱い、切り詰めたファイルは保存しません。</p>
	 */
	private static final long MAX_BODY_BYTES = 256L * 1024 * 1024;

	/**
	 * クローラを生成します。
	 *
	 * <p>開始URIがWayback Machine（web.archive.org）のスナップショットの場合は、取得対象URIを
	 * RAW（id_）モードへ正規化します（埋め込みリソースの取得を安定させるため）。</p>
	 *
	 * @param startUri 開始URI
	 * @param outputRoot 出力先ルートディレクトリ
	 * @param maxDepth クロール最大深度（開始URIが0）
	 * @param sameHostOnly 同一ホストのURIのみに限定する場合はtrue
	 * @param userAgent HTTPリクエストのUser-Agent
	 * @param timeoutMillis タイムアウト（ミリ秒）
	 * @param overwrite 既存ファイルを上書きする場合はtrue
	 */
	public Crawler(URI startUri, Path outputRoot, int maxDepth, boolean sameHostOnly, String userAgent,
			int timeoutMillis, boolean overwrite) {
		this(startUri, outputRoot, maxDepth, sameHostOnly, userAgent, timeoutMillis, overwrite,
				new DefaultCredentialPrompter(null));
	}

	/**
	 * クローラを生成します。
	 *
	 * @param startUri 開始URI
	 * @param outputRoot 出力先ルートディレクトリ
	 * @param maxDepth クロール最大深度（開始URIが0）
	 * @param sameHostOnly 同一ホストのURIのみに限定する場合はtrue
	 * @param userAgent HTTPリクエストのUser-Agent
	 * @param timeoutMillis タイムアウト（ミリ秒）
	 * @param overwrite 既存ファイルを上書きする場合はtrue
	 * @param credentialPrompter BASIC認証が要求された場合に資格情報を取得するためのプロンプタ（nullの場合はデフォルト）
	 */
	public Crawler(URI startUri, Path outputRoot, int maxDepth, boolean sameHostOnly, String userAgent,
			int timeoutMillis, boolean overwrite, CredentialPrompter credentialPrompter) {
		this.startUri = stripFragment(CrawlUtils.toInternetArchiveRaw(startUri));
		this.outputRoot = outputRoot;
		this.maxDepth = maxDepth;
		this.sameHostOnly = sameHostOnly;
		this.userAgent = userAgent;
		this.timeoutMillis = timeoutMillis;
		this.overwrite = overwrite;
		this.credentialPrompter = credentialPrompter != null ? credentialPrompter : new DefaultCredentialPrompter(null);
		HttpClient.Builder clientBuilder = HttpClient.newBuilder()
				.version(HttpClient.Version.HTTP_2)
				// Redirects are followed manually in doFetch so that cookies are
				// carried through every hop and credentials are never forwarded
				// to a different origin.
				.followRedirects(HttpClient.Redirect.NEVER)
				.cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL));
		if (timeoutMillis > 0) {
			clientBuilder.connectTimeout(Duration.ofMillis(timeoutMillis));
		}
		this.httpClient = clientBuilder.build();
	}

	/**
	 * URIからフラグメント（#...）を取り除きます。
	 *
	 * <p>{@link HttpRequest} はフラグメント付きURIを受け付けないため、開始URI用に正規化します。</p>
	 */
	private static URI stripFragment(URI uri) {
		if (uri == null || uri.getFragment() == null) {
			return uri;
		}
		// Cut the raw string at '#' so percent-escapes stay intact
		// (rebuilding from decoded components would rewrite %2F etc.).
		String raw = uri.toString();
		int hash = raw.indexOf('#');
		return hash < 0 ? uri : URI.create(raw.substring(0, hash));
	}

	/**
	 * クロールを実行します。
	 *
	 * <p>開始URIから幅優先で辿り、取得できたレスポンスボディをローカルへ保存します。HTMLの場合は
	 * a/link/script/img/source/video/audio からリンク先を抽出し、深度上限までキューに追加します。</p>
	 */
	public void crawl() {
		Deque<CrawlTask> queue = new ArrayDeque<>();
		queue.add(new CrawlTask(startUri, 0));
		while (!queue.isEmpty()) {
			CrawlTask task = queue.removeFirst();
			URI uri = task.uri;
			if (visited.contains(uri)) {
				continue;
			}
			visited.add(uri);
			try {
				CrawlResult result = fetch(uri);
				save(uri, result);
				if (result.isHtml && task.depth < maxDepth) {
					enqueueLinks(queue, result, task.depth + 1);
				}
			} catch (IOException e) {
				if (Thread.currentThread().isInterrupted()) {
					System.err.println("Crawl interrupted at " + uri);
					break;
				}
				System.err.println("Failed to fetch " + uri + " : " + e.getMessage());
			}
		}
	}

	/**
	 * 指定URIのコンテンツを取得します。
	 *
	 * <p>HTTP/HTTPSで接続し、ステータスコードが401でBASIC認証チャレンジの場合は
	 * 最大 {@value Configurations#MAX_BASIC_AUTH_RETRIES} 回まで再試行します。</p>
	 *
	 * @param uri 取得対象URI
	 * @return 取得結果（ボディ/Content-Type/文字コード/HTML解析結果）
	 * @throws IOException 取得に失敗した場合
	 */
	private CrawlResult fetch(URI uri) throws IOException {
		return fetch(uri, 0);
	}

	/**
	 * 指定URIのコンテンツを取得します（BASIC認証の再試行回数つき）。
	 *
	 * @param uri 取得対象URI
	 * @param basicAuthAttempt BASIC認証の試行回数（内部再帰用）
	 * @return 取得結果（ボディ/Content-Type/文字コード/HTML解析結果）
	 * @throws IOException 取得に失敗した場合
	 */
	private CrawlResult fetch(URI uri, int basicAuthAttempt) throws IOException {
		return doFetch(uri, null, basicAuthAttempt, null);
	}

	/**
	 * Authorizationヘッダを付与して指定URIを取得します（BASIC認証用）。
	 *
	 * <p>401(BASIC)が返った場合は、当該スコープのキャッシュをクリアして再プロンプトし、
	 * 規定回数まで再試行します。</p>
	 *
	 * @param uri 取得対象URI
	 * @param authorizationHeader 送信するAuthorizationヘッダ値（例: "Basic ..."）
	 * @param basicAuthAttempt BASIC認証の試行回数（内部再帰用）
	 * @param realm 認証レルム（WWW-Authenticateのrealm）
	 * @return 取得結果
	 * @throws IOException 取得に失敗した場合
	 */
	private CrawlResult fetchWithAuthorization(URI uri, String authorizationHeader, int basicAuthAttempt, String realm)
			throws IOException {
		return doFetch(uri, authorizationHeader, basicAuthAttempt, realm);
	}

	/**
	 * 指定URIのコンテンツをHTTP/2で取得します。
	 *
	 * <p>リダイレクトは手動で辿ります。各ホップでCookieが保持され（{@link CookieManager}）、
	 * 別オリジンへの転送時にAuthorizationを引き継がないためです。</p>
	 *
	 * @param uri 取得対象URI
	 * @param authorizationHeader 明示的に付与するAuthorizationヘッダ値（nullの場合はキャッシュから解決）
	 * @param basicAuthAttempt BASIC認証の試行回数（内部再帰用）
	 * @param realm 認証レルム（キャッシュクリア用、null可）
	 * @return 取得結果
	 * @throws IOException 取得に失敗した場合
	 */
	private CrawlResult doFetch(URI uri, String authorizationHeader, int basicAuthAttempt, String realm)
			throws IOException {
		URI current = uri;
		String auth = authorizationHeader;
		for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
			applyRequestDelay();
			HttpRequest.Builder builder = HttpRequest.newBuilder(current);
			if (timeoutMillis > 0) {
				builder.timeout(Duration.ofMillis(timeoutMillis));
			}
			builder.GET();
			applyCommonHeaders(builder, current);

			String sentAuth = auth != null ? auth : resolvePreemptiveBasicAuth(current);
			if (sentAuth != null) {
				builder.header("Authorization", sentAuth);
			}

			long deadlineNanos = timeoutMillis > 0
					? System.nanoTime() + Duration.ofMillis(timeoutMillis).toNanos()
					: Long.MAX_VALUE;
			HttpResponse<InputStream> response;
			try {
				response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IOException("Interrupted while fetching " + current, e);
			}
			int status = response.statusCode();

			// Redirect: follow manually, forwarding credentials only to the same origin.
			String location = response.headers().firstValue("Location").orElse(null);
			if (status >= 300 && status < 400 && location != null && !location.trim().isEmpty()) {
				closeQuietly(response.body());
				if (hop == MAX_REDIRECTS) {
					throw new IOException("Too many redirects for " + uri);
				}
				URI next;
				try {
					next = current.resolve(location.trim());
				} catch (IllegalArgumentException e) {
					throw new IOException("Invalid redirect location '" + location + "' for " + current, e);
				}
				if (!CrawlUtils.isHttp(next)) {
					throw new IOException("Unsupported redirect scheme for " + next);
				}
				if (!sameOrigin(current, next)) {
					auth = null;
				}
				current = next;
				continue;
			}

			List<String> wwwAuthValues = response.headers().allValues("WWW-Authenticate");
			String wwwAuthenticate = wwwAuthValues.isEmpty() ? null : String.join(", ", wwwAuthValues);
			if (status == 401 && CrawlUtils.isBasicAuthChallenge(wwwAuthenticate)
					&& basicAuthAttempt < Configurations.MAX_BASIC_AUTH_RETRIES) {
				closeQuietly(response.body());
				if (sentAuth != null) {
					// Credentials were sent and rejected. Clear them so the prompt
					// does not hand back the same rejected credentials.
					clearBasicAuth(current, realm);
					clearBasicAuth(current, CrawlUtils.parseBasicRealm(wwwAuthenticate));
				}
				String newRealm = CrawlUtils.parseBasicRealm(wwwAuthenticate);
				String authHeader = resolveOrPromptBasicAuth(current, newRealm);
				if (authHeader == null) {
					throw new IOException("Basic auth cancelled for " + current);
				}
				// Retry the URI that actually issued the challenge. After a
				// cross-origin redirect that is 'current', not the original 'uri';
				// sending the new credentials to 'uri' would leak them.
				return fetchWithAuthorization(current, authHeader, basicAuthAttempt + 1, newRealm);
			}

			if (status >= 400) {
				closeQuietly(response.body());
				throw new IOException("HTTP " + status + " for " + current);
			}

			byte[] body;
			if (timeoutMillis > 0) {
				// A blocking read does not notice the deadline by itself, so close
				// the stream when it passes; the read then fails with IOException.
				long remainingMillis = Math.max(1L,
						Duration.ofNanos(deadlineNanos - System.nanoTime()).toMillis());
				java.util.concurrent.ScheduledFuture<?> watchdog = BODY_WATCHDOG.schedule(() -> {
					closeQuietly(response.body());
				}, remainingMillis, java.util.concurrent.TimeUnit.MILLISECONDS);
				try {
					body = readBody(response, deadlineNanos, current);
				} finally {
					watchdog.cancel(false);
				}
			} else {
				body = readBody(response, deadlineNanos, current);
			}
			String contentType = response.headers().firstValue("Content-Type").orElse("");
			Charset charset = parseCharset(contentType);
			Document document = null;
			boolean isHtml = contentType.toLowerCase(Locale.ENGLISH).contains("text/html");
			if (isHtml) {
				try (ByteArrayInputStream in = new ByteArrayInputStream(body)) {
					document = Jsoup.parse(in, charset.name(), current.toString());
				}
			}
			return new CrawlResult(body, contentType, charset, document, isHtml);
		}
		throw new IOException("Too many redirects for " + uri);
	}

	/**
	 * 文字列中の文字の出現回数を数えます。
	 */
	private static int countChar(String value, char c) {
		int count = 0;
		for (int i = 0; i < value.length(); i++) {
			if (value.charAt(i) == c) {
				count++;
			}
		}
		return count;
	}

	/**
	 * 2つのURIが同一オリジン（scheme/host/port）かどうかを判定します。
	 */
	private boolean sameOrigin(URI a, URI b) {
		if (a == null || b == null) {
			return false;
		}
		String schemeA = a.getScheme() != null ? a.getScheme().toLowerCase(Locale.ENGLISH) : "";
		String schemeB = b.getScheme() != null ? b.getScheme().toLowerCase(Locale.ENGLISH) : "";
		String hostA = a.getHost() != null ? a.getHost().toLowerCase(Locale.ENGLISH) : "";
		String hostB = b.getHost() != null ? b.getHost().toLowerCase(Locale.ENGLISH) : "";
		int portA = a.getPort() != -1 ? a.getPort() : CrawlUtils.defaultPortForScheme(schemeA);
		int portB = b.getPort() != -1 ? b.getPort() : CrawlUtils.defaultPortForScheme(schemeB);
		return schemeA.equals(schemeB) && hostA.equals(hostB) && portA == portB;
	}

	/**
	 * レスポンスボディを読み切ります。
	 *
	 * <p>Content-Encoding（gzip/deflate）を展開しつつ、サイズ上限
	 * {@value #MAX_BODY_BYTES} バイトと、リクエスト開始からの期限
	 * （timeoutMillis）を守ります。deflateはzlib形式とraw DEFLATE形式の
	 * 両方に対応します（raw形式の再試行のため、この場合のみ原バイトを保持します）。</p>
	 */
	private byte[] readBody(HttpResponse<InputStream> response, long deadlineNanos, URI uri) throws IOException {
		String encoding = response.headers().firstValue("Content-Encoding").orElse("")
				.toLowerCase(Locale.ENGLISH);
		try (InputStream rawStream = response.body()) {
			if (encoding.contains("deflate")) {
				byte[] raw = readAllLimited(rawStream, deadlineNanos, uri);
				try {
					return readAllLimited(new InflaterInputStream(new ByteArrayInputStream(raw)),
							deadlineNanos, uri);
				} catch (IOException e) {
					// Retry as raw DEFLATE (no zlib header), as served by some servers.
					return readAllLimited(
							new InflaterInputStream(new ByteArrayInputStream(raw), new Inflater(true)),
							deadlineNanos, uri);
				}
			}
			InputStream in = rawStream;
			if (encoding.contains("gzip")) {
				in = new GZIPInputStream(rawStream);
			}
			return readAllLimited(in, deadlineNanos, uri);
		}
	}

	/**
	 * ストリームを上限と期限を守りながら読み切ります。
	 */
	private byte[] readAllLimited(InputStream in, long deadlineNanos, URI uri) throws IOException {
		try (InputStream stream = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
			byte[] buf = new byte[8192];
			long total = 0;
			int n;
			while ((n = stream.read(buf)) != -1) {
				total += n;
				if (total > MAX_BODY_BYTES) {
					throw new IOException("Response body exceeds " + MAX_BODY_BYTES + " bytes for " + uri);
				}
				if (System.nanoTime() > deadlineNanos) {
					throw new IOException("Timed out reading body for " + uri);
				}
				out.write(buf, 0, n);
			}
			return out.toByteArray();
		}
	}

	/**
	 * ストリームを静かに閉じます。
	 */
	private void closeQuietly(InputStream in) {
		if (in != null) {
			try {
				in.close();
			} catch (IOException e) {
				// ignore
			}
		}
	}

	/**
	 * Content-Typeヘッダから文字コードを解決します（取得できない場合はUTF-8）。
	 */
	private Charset parseCharset(String contentType) {
		if (contentType != null) {
			for (String part : contentType.split(";")) {
				String trimmed = part.trim();
				if (trimmed.toLowerCase(Locale.ENGLISH).startsWith("charset=")) {
					String name = trimmed.substring("charset=".length()).replace("\"", "").trim();
					try {
						return Charset.forName(name);
					} catch (IllegalCharsetNameException | UnsupportedCharsetException e) {
						return StandardCharsets.UTF_8;
					}
				}
			}
		}
		return StandardCharsets.UTF_8;
	}

	/**
	 * 開始URLをRefererとして使う際の値を、送信先に応じて制限します。
	 *
	 * <p>同一オリジン宛ては開始URLそのまま、別オリジン宛てはオリジン部分のみ、
	 * HTTPSの開始URLからHTTP宛てへは送りません（開始URLのクエリ等の秘密情報を
	 * 外部へ漏らさないため）。</p>
	 */
	private String scopedReferer(URI target) {
		if (startUri == null || target == null) {
			return null;
		}
		if (sameOrigin(startUri, target)) {
			return startUri.toString();
		}
		String startScheme = startUri.getScheme() != null
				? startUri.getScheme().toLowerCase(Locale.ENGLISH) : "";
		String targetScheme = target.getScheme() != null
				? target.getScheme().toLowerCase(Locale.ENGLISH) : "";
		if ("https".equals(startScheme) && !"https".equals(targetScheme)) {
			return null;
		}
		if (startUri.getHost() == null) {
			return null;
		}
		StringBuilder sb = new StringBuilder();
		sb.append(startScheme).append("://").append(startUri.getHost());
		if (startUri.getPort() != -1) {
			sb.append(':').append(startUri.getPort());
		}
		sb.append('/');
		return sb.toString();
	}

	/**
	 * ブラウザに近い共通ヘッダをリクエストへ適用します。
	 *
	 * <p>Connectionヘッダは {@link HttpClient} の制限ヘッダのため設定しません
	 * （接続管理はHttpClient側で行われます）。</p>
	 */
	private void applyCommonHeaders(HttpRequest.Builder builder, URI uri) {
		builder.header("User-Agent", userAgent);
		builder.header("Accept", Configurations.ACCEPT);
		builder.header("Accept-Language", Configurations.ACCEPT_LANGUAGE);
		builder.header("Accept-Encoding", Configurations.ACCEPT_ENCODING);
		builder.header("Upgrade-Insecure-Requests", "1");
		builder.header("Sec-Fetch-Dest", Configurations.SEC_FETCH_DEST);
		builder.header("Sec-Fetch-Mode", Configurations.SEC_FETCH_MODE);
		builder.header("Sec-Fetch-Site", Configurations.SEC_FETCH_SITE);
		builder.header("Sec-Fetch-User", Configurations.SEC_FETCH_USER);
		builder.header("Sec-GPC", Configurations.SEC_GPC);
		builder.header("Priority", Configurations.PRIORITY);
		if (Configurations.SEND_ALT_USED && uri != null && uri.getHost() != null) {
			builder.header("Alt-Used", uri.getHost());
		}
		String referer = Configurations.REFERER;
		if (referer == null || referer.isEmpty()) {
			referer = scopedReferer(uri);
		}
		if (referer != null && !referer.isEmpty()) {
			builder.header("Referer", referer);
		}
		// Session cookies are handled by the client's CookieManager (scoped per
		// host and carried through redirects). EXTRA_COOKIE is an additional
		// manually configured cookie and is sent alongside them, not instead of them.
		if (Configurations.EXTRA_COOKIE != null && !Configurations.EXTRA_COOKIE.trim().isEmpty()) {
			builder.header("Cookie", Configurations.EXTRA_COOKIE.trim());
		}
	}

	/**
	 * 短い待機を入れて連続アクセスを緩和します。
	 */
	private void applyRequestDelay() {
		int baseDelay = Configurations.REQUEST_DELAY_MILLIS;
		if (baseDelay <= 0) {
			return;
		}
		int jitter = ThreadLocalRandom.current().nextInt(0, 250);
		try {
			Thread.sleep(baseDelay + jitter);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	/**
	 * 事前送信（preemptive）用のBASIC認証ヘッダをキャッシュから解決します。
	 *
	 * @param uri 対象URI
	 * @return Authorizationヘッダ値（ない場合はnull）
	 */
	private String resolvePreemptiveBasicAuth(URI uri) {
		AuthScope hostScope = AuthScope.forHost(uri, null);
		String hostAuth = basicAuthCache.get(hostScope);
		if (hostAuth != null) {
			return hostAuth;
		}
		return null;
	}

	/**
	 * BASIC認証ヘッダを解決します。
	 *
	 * <p>スコープ（host/port + realm）に紐づくキャッシュがあればそれを返し、
	 * なければ {@link CredentialPrompter} によりユーザーへ入力を促します。</p>
	 *
	 * @param uri 対象URI
	 * @param realm 認証レルム（null可）
	 * @return Authorizationヘッダ値（キャンセル/未入力の場合はnull）
	 */
	private String resolveOrPromptBasicAuth(URI uri, String realm) {
		AuthScope realmScope = AuthScope.forHost(uri, realm);
		String realmAuth = basicAuthCache.get(realmScope);
		if (realmAuth != null) {
			return realmAuth;
		}

		BasicCredentials creds = credentialPrompter.promptBasic(uri, realm);
		if (creds == null || creds.username == null || creds.username.trim().isEmpty()) {
			return null;
		}
		String authHeader;
		try {
			authHeader = "Basic " + Base64.getEncoder()
					.encodeToString((creds.username + ":" + new String(creds.password))
							.getBytes(StandardCharsets.ISO_8859_1));
		} finally {
			Arrays.fill(creds.password, '\0');
		}

		// Cache by realm (if present) and also by host so we can send it preemptively next time.
		basicAuthCache.put(realmScope, authHeader);
		basicAuthCache.put(AuthScope.forHost(uri, null), authHeader);
		return authHeader;
	}

	/**
	 * 指定スコープのBASIC認証キャッシュをクリアします。
	 *
	 * @param uri 対象URI
	 * @param realm 認証レルム（null可）
	 */
	private void clearBasicAuth(URI uri, String realm) {
		basicAuthCache.remove(AuthScope.forHost(uri, realm));
		basicAuthCache.remove(AuthScope.forHost(uri, null));
	}

	/**
	 * 取得したコンテンツをローカルファイルへ保存します。
	 *
	 * @param uri 元のURI
	 * @param result 取得結果
	 * @throws IOException 保存に失敗した場合
	 */
	private void save(URI uri, CrawlResult result) throws IOException {
		Path filePath = toPath(uri, result.contentType);
		Files.createDirectories(filePath.getParent());
		if (Files.exists(filePath) && !overwrite) {
			System.out.println("Skip existing " + filePath);
			return;
		}
		Files.write(filePath, result.body);
		System.out.println("Saved " + uri + " -> " + filePath);
	}

	/**
	 * HTMLからリンク先を抽出し、次のクロール対象としてキューへ追加します。
	 *
	 * @param queue 追加先キュー
	 * @param result 取得結果（HTMLのDocumentを含む想定）
	 * @param nextDepth 次に付与する深度
	 */
	private void enqueueLinks(Deque<CrawlTask> queue, CrawlResult result, int nextDepth) {
		if (result.document == null) {
			return;
		}
		List<String> targets = new ArrayList<>();
		Elements links = result.document
				.select("a[href], link[href], script[src], img[src], source[src], video[src], audio[src]");
		for (Element el : links) {
			boolean isHrefLink = el.hasAttr("href");
			String url = isHrefLink ? el.attr("abs:href") : el.attr("abs:src");
			targets.add(url);
		}
		// JS描画前提のページ（BOOTH等）では商品リンクが<a href>ではなく
		// 埋め込みJSON内に絶対URLで含まれるだけのことがあるため、
		// HTML本文中の絶対URLも候補に加える（同一ホスト／静的アセット判定は下記で共通）。
		String scanText = new String(result.body, result.charset)
				.replace("\\/", "/")
				.replace("&amp;", "&");
		Matcher matcher = EMBEDDED_ABSOLUTE_URL.matcher(scanText);
		while (matcher.find()) {
			String found = matcher.group();
			// Trim punctuation that belongs to the surrounding markup/sentence.
			// A trailing ')' is trimmed only when it has no matching '(' inside
			// the URL, so balanced parentheses in a path are preserved.
			while (!found.isEmpty()) {
				char last = found.charAt(found.length() - 1);
				if (last == '.' || last == ',' || last == ';') {
					found = found.substring(0, found.length() - 1);
				} else if (last == ')' && countChar(found, ')') > countChar(found, '(')) {
					found = found.substring(0, found.length() - 1);
				} else {
					break;
				}
			}
			targets.add(found);
		}
		for (String url : targets) {
			URI candidate = normalize(url);
			if (candidate == null) {
				continue;
			}
			if (!CrawlUtils.isHttp(candidate)) {
				continue;
			}
			if (sameHostOnly && !CrawlUtils.sameHost(startUri, candidate) && !isOffHostAsset(url)) {
				continue;
			}
			if (visited.contains(candidate)) {
				continue;
			}
			queue.add(new CrawlTask(candidate, nextDepth));
		}
	}

	/**
	 * 同一ホスト制限時でも許可する外部静的アセットかを判定します。
	 */
	private boolean isOffHostAsset(String url) {
		if (url == null) {
			return false;
		}
		String lower = url.toLowerCase(Locale.ENGLISH);
		int q = lower.indexOf('?');
		if (q >= 0) {
			lower = lower.substring(0, q);
		}
		int hash = lower.indexOf('#');
		if (hash >= 0) {
			lower = lower.substring(0, hash);
		}
		return lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png")
				|| lower.endsWith(".gif") || lower.endsWith(".webp") || lower.endsWith(".svg")
				|| lower.endsWith(".css") || lower.endsWith(".js") || lower.endsWith(".ico")
				|| lower.endsWith(".mp4") || lower.endsWith(".webm") || lower.endsWith(".mp3")
				|| lower.endsWith(".woff") || lower.endsWith(".woff2") || lower.endsWith(".ttf")
				|| lower.endsWith(".otf");
	}

	/**
	 * URL文字列を正規化してURIに変換します。
	 *
	 * <p>フラグメント（#...）は保存ファイル名や訪問判定の揺れを避けるため除去します。</p>
	 *
	 * @param url URL文字列
	 * @return 正規化済みURI（不正な場合はnull）
	 */
	private URI normalize(String url) {
		if (url == null || url.trim().isEmpty()) {
			return null;
		}
		try {
			URI uri = new URI(url.trim());
			if (uri.getFragment() != null) {
				uri = new URI(uri.getScheme(), uri.getAuthority(), uri.getPath(), uri.getQuery(), null);
			}
			if (uri.getScheme() == null) {
				uri = startUri.resolve(uri);
			}
			uri = uri.normalize();
			uri = CrawlUtils.toInternetArchiveRaw(uri);
			return uri;
		} catch (URISyntaxException e) {
			return null;
		}
	}

	/**
	 * HTML本文（埋め込みJSON等）から絶対URLを抽出するためのパターン.
	 *
	 * <p>クエリ区切りの {@code &} は含めますが、HTMLエンティティ
	 * （{@code &quot;} {@code &lt;} {@code &gt;} {@code &#...;}）の開始となる
	 * {@code &} では止めることで、エスケープされた区切りを取り込まないようにします。
	 * 走査前に {@code &amp;} は {@code &} へ、JSONエスケープの {@code \/} は {@code /} へ戻します。</p>
	 */
	private static final Pattern EMBEDDED_ABSOLUTE_URL = Pattern.compile(
			"https?://(?:[A-Za-z0-9\\-._~:/?#\\[\\]@!$()*+,;=%]|&(?!quot;|lt;|gt;|#))++");

	/**
	 * パスセグメント（ディレクトリ名）の最大文字数.
	 *
	 * <p>この長さを超えるセグメントはSHA-1ショートハッシュを末尾に付与して切り詰めます。</p>
	 */
	private static final int MAX_SEGMENT_LENGTH = 100;

	/**
	 * ファイル名（拡張子を除く部分）の最大文字数.
	 *
	 * <p>この長さを超える場合はSHA-1ショートハッシュを末尾に付与して切り詰めます。</p>
	 */
	private static final int MAX_FILENAME_BASE_LENGTH = 200;

	/**
	 * URIをローカルファイルシステム上のパスへ変換します。
	 *
	 * <p>host をルート配下の第1セグメントにし、path/query を安全なファイル名へ変換します。
	 * pathがディレクトリで終わる場合は index.* を採用します。
	 * 各パスセグメントは {@value #MAX_SEGMENT_LENGTH} 文字以内、
	 * ファイル名（拡張子除く）は {@value #MAX_FILENAME_BASE_LENGTH} 文字以内に切り詰めます。</p>
	 *
	 * @param uri 対象URI
	 * @param contentType Content-Type（拡張子推定に利用）
	 * @return 保存先パス
	 */
	private Path toPath(URI uri, String contentType) {
		String host = uri.getHost() != null ? uri.getHost() : "unknown_host";
		String rawPath = uri.getPath();
		String path = (rawPath == null || rawPath.isEmpty()) ? "/" : rawPath;
		String[] segments = path.split("/");
		List<String> safeSegments = new ArrayList<>();
		for (String segment : segments) {
			if (segment.isEmpty()) {
				continue;
			}
			String safe = CrawlUtils.sanitize(segment);
			safeSegments.add(CrawlUtils.truncateSegment(safe, MAX_SEGMENT_LENGTH));
		}
		String ext;
		String fileNameBase;
		if (path.endsWith("/")) {
			ext = CrawlUtils.extensionFrom(contentType, null);
			if (ext == null) {
				ext = "";
			}
			fileNameBase = "index";
		} else {
			String last = safeSegments.isEmpty() ? "index" : safeSegments.remove(safeSegments.size() - 1);
			String withExt = CrawlUtils.appendExtensionIfMissing(last, contentType);
			int dotIndex = withExt.lastIndexOf('.');
			if (dotIndex >= 0) {
				fileNameBase = withExt.substring(0, dotIndex);
				ext = withExt.substring(dotIndex);
			} else {
				fileNameBase = withExt;
				ext = "";
			}
		}
		String query = uri.getQuery();
		if (query != null && !query.isEmpty()) {
			fileNameBase = fileNameBase + "__" + CrawlUtils.sanitize(query);
		}
		fileNameBase = CrawlUtils.truncateSegment(fileNameBase, MAX_FILENAME_BASE_LENGTH);
		String fileName = fileNameBase + ext;
		Path resolved = outputRoot.resolve(host);
		for (String segment : safeSegments) {
			resolved = resolved.resolve(segment);
		}
		return resolved.resolve(fileName);
	}
}
