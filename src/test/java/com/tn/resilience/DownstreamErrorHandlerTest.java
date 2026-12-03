package com.tn.resilience;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.time.Duration;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.ResponseCreator;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import com.tn.resilience.ServiceUnavailableException.Reason;

class DownstreamErrorHandlerTest
{
  private static final String EMAIL = "alice@example.com";
  private static final String SEARCH = "http://profile-service/v1/profiles?q=email%20%3D%20" + EMAIL;
  private static final String BY_EMAIL = "http://profile-service/v1/profiles/by-email/" + EMAIL;

  private final DownstreamErrorHandler handler = new DownstreamErrorHandler();

  @Test
  void shouldAnswerUnavailableWhenAServiceFails()
  {
    ResponseEntity<Void> response = handler.downstreamUnavailable(HttpServerErrorException.create(HttpStatus.INTERNAL_SERVER_ERROR, "boom", HttpHeaders.EMPTY, new byte[0], null));

    assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
    assertNull(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER));
  }

  @Test
  void shouldAnswerUnavailableWhenAServiceCannotBeReached()
  {
    ResponseEntity<Void> response = handler.downstreamUnavailable(new ResourceAccessException("I/O error", new IOException("connection refused")));

    assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
  }

  @Test
  void shouldSayWhenToTryAgainWhenTheCircuitIsOpen()
  {
    ServiceUnavailableException open = new ServiceUnavailableException("spot-service", Reason.CIRCUIT_OPEN, Duration.ofSeconds(10), null);

    ResponseEntity<Void> response = handler.downstreamUnavailable(new ResourceAccessException("I/O error", open));

    assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
    assertEquals("10", response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER));
  }

  @Test
  void shouldRoundWaitUpToWholeSeconds()
  {
    ServiceUnavailableException limited = new ServiceUnavailableException("spot-service", Reason.RATE_LIMITED, Duration.ofMillis(200), null);

    assertEquals("1", handler.downstreamUnavailable(new ResourceAccessException("I/O error", limited)).getHeaders().getFirst(HttpHeaders.RETRY_AFTER));
  }

  @Test
  void shouldAnswerUnavailableAndNeverTooManyRequestsWhenOurOwnLimitIsReached()
  {
    ServiceUnavailableException limited = new ServiceUnavailableException("profile-service", Reason.RATE_LIMITED, Duration.ofSeconds(1), null);

    ResponseEntity<Void> response = handler.downstreamUnavailable(new ResourceAccessException("I/O error", limited));

    assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
  }

  @Test
  void shouldAnswerUnavailableWithoutAWaitWhenAllPlacesAreTaken()
  {
    ServiceUnavailableException full = new ServiceUnavailableException("spot-service", Reason.BULKHEAD_FULL, null, null);

    ResponseEntity<Void> response = handler.downstreamUnavailable(new ResourceAccessException("I/O error", full));

    assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
    assertNull(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER));
  }

  @Test
  void shouldPassOnAServicesOwnWaitWhenItIsUnavailable()
  {
    HttpHeaders headers = new HttpHeaders();
    headers.set(HttpHeaders.RETRY_AFTER, "30");

    ResponseEntity<Void> response = handler.downstreamUnavailable(HttpServerErrorException.create(HttpStatus.SERVICE_UNAVAILABLE, "busy", headers, new byte[0], null));

    assertEquals("30", response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER));
  }

  @Test
  void shouldPassOnAServicesTooManyRequestsAsTheRuleItIs()
  {
    HttpHeaders headers = new HttpHeaders();
    headers.set(HttpHeaders.RETRY_AFTER, "86400");

    ResponseEntity<Void> response = handler.downstreamRejected(HttpClientErrorException.create(HttpStatus.TOO_MANY_REQUESTS, "slow down", headers, new byte[0], null));

    assertEquals(HttpStatus.TOO_MANY_REQUESTS, response.getStatusCode());
    assertEquals("86400", response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER));
  }

  /**
   * A search for users by an email address fails downstream, and the service's answer says what it could not run: the line says how it
   * failed, never what the service answered.
   */
  @Test
  void shouldNotLogTheBodyAnsweredWhenAServiceFails()
  {
    RestClientException failed = call(SEARCH, withServerError().body("could not run q=email = " + EMAIL));

    assertTrue(failed.getMessage().contains(EMAIL), "the scenario: Spring's message holds the body answered: " + failed.getMessage());
    assertEquals("reason=500 Internal Server Error", logged(loggedWhileHandling(failed)));
  }

  /** A profile is read by an email address in its path and the service cannot be reached: the line says why, with the URL called taken out. */
  @Test
  void shouldNotLogTheUrlCalledWhenAServiceCannotBeReached()
  {
    RestClientException failed = call(BY_EMAIL, withException(new ConnectException("Connection refused")));

    assertTrue(failed.getMessage().contains(EMAIL), "the scenario: Spring's message holds the URL called: " + failed.getMessage());
    assertEquals("reason=I/O error on GET request for \"[uri]\": Connection refused", logged(loggedWhileHandling(failed)));
  }

  /** Spring takes the query out of the URL it names, but a cause's own message may name one whole. */
  @Test
  void shouldNotLogAUrlACauseNames()
  {
    RestClientException failed = call(SEARCH, withException(new ConnectException("Connection refused: " + SEARCH)));

    assertTrue(failed.getMessage().contains(EMAIL), "the scenario: the cause's message holds the URL called: " + failed.getMessage());
    assertEquals("reason=I/O error on GET request for \"[uri]\": Connection refused: [uri]", logged(loggedWhileHandling(failed)));
  }

  @Test
  void shouldTakeEveryUriOutOfAReason()
  {
    assertEquals(
      "I/O error on GET request for \"[uri]\": redirected to [uri] from [uri]",
      DownstreamErrorHandler.reason(
        new ResourceAccessException(
          "I/O error on GET request for \"http://profile-service/v1/profiles?q=email%20%3D%20alice\": redirected to "
            + "https://other:8443/a?b=c from HTTP://x/y#z",
          new IOException()
        )
      )
    );
  }

  @Test
  void shouldGiveTheExceptionsTypeAsTheReasonWhenItHasNoMessage()
  {
    assertEquals(ResourceAccessException.class.getName(), DownstreamErrorHandler.reason(new ResourceAccessException(null)));
  }

  /** A caller is told no reason at all: the answer has no body. */
  @Test
  void shouldAnswerWithNoBody()
  {
    assertNull(handler.downstreamUnavailable(call(SEARCH, withServerError().body(EMAIL))).getBody());
  }

  @Test
  void shouldPassOnAnyOtherClientErrorAsItIs()
  {
    ResponseEntity<Void> response = handler.downstreamRejected(HttpClientErrorException.create(HttpStatus.NOT_FOUND, "no", HttpHeaders.EMPTY, new byte[0], null));

    assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
  }

  /** A real client's call, so the exception is the one Spring throws, with its own message. */
  private static RestClientException call(String url, ResponseCreator answer)
  {
    RestClient.Builder builder = RestClient.builder();
    MockRestServiceServer.bindTo(builder).build().expect(requestTo(url)).andRespond(answer);
    RestClient client = builder.build();

    return assertThrows(RestClientException.class, () -> client.get().uri(URI.create(url)).retrieve().toBodilessEntity());
  }

  private ILoggingEvent loggedWhileHandling(RestClientException failed)
  {
    Logger logger = (Logger)LoggerFactory.getLogger(DownstreamErrorHandler.class);
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    try
    {
      handler.downstreamUnavailable(failed);
    }
    finally
    {
      logger.detachAppender(appender);
    }

    assertEquals(1, appender.list.size());

    return appender.list.getFirst();
  }

  /** What the line holds beside its message: the reason is a field of it. */
  private static String logged(ILoggingEvent line)
  {
    assertEquals("Downstream service unavailable", line.getFormattedMessage());
    assertEquals(1, line.getArgumentArray().length);

    return line.getArgumentArray()[0].toString();
  }
}
