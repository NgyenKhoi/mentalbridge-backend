package com.mentalbridge.care.shared;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.ConversionNotSupportedException;
import org.springframework.beans.TypeMismatchException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.validation.BindException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;

@RestControllerAdvice
public class ApiExceptionHandler {

	private static final Logger LOGGER = LoggerFactory.getLogger(ApiExceptionHandler.class);

	@ExceptionHandler(ApiException.class)
	ProblemDetail domain(ApiException exception, HttpServletRequest request) {
		return problem(exception.status(), exception.code(), exception.getMessage(), exception.violations(), request);
	}

	@ExceptionHandler(MethodArgumentNotValidException.class)
	ProblemDetail bodyValidation(MethodArgumentNotValidException exception, HttpServletRequest request) {
		var violations = exception.getBindingResult().getFieldErrors().stream()
				.map(error -> new ApiException.FieldViolation(error.getField(), "INVALID_VALUE", error.getDefaultMessage()))
				.toList();
		return problem(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Request validation failed", violations, request);
	}

	@ExceptionHandler(MissingRequestHeaderException.class)
	ProblemDetail missingHeader(MissingRequestHeaderException exception, HttpServletRequest request) {
		if ("X-Anonymous-Session-Token".equalsIgnoreCase(exception.getHeaderName())) {
			return problem(HttpStatus.UNAUTHORIZED, "INVALID_ANONYMOUS_SESSION",
					"Anonymous assessment session is invalid", List.of(), request);
		}
		return problem(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Request validation failed", List.of(), request);
	}

	@ExceptionHandler({ HandlerMethodValidationException.class, HttpMessageNotReadableException.class,
			MethodArgumentTypeMismatchException.class, TypeMismatchException.class, BindException.class,
			ConstraintViolationException.class })
	ProblemDetail requestValidation(Exception exception, HttpServletRequest request) {
		return problem(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Request validation failed", List.of(), request);
	}

	@ExceptionHandler({ Exception.class, ConversionNotSupportedException.class })
	ResponseEntity<ProblemDetail> unhandled(Exception exception, HttpServletRequest request) throws Exception {
		if (exception instanceof AccessDeniedException || exception instanceof AuthenticationException) throw exception;
		if (exception instanceof ErrorResponse response && response.getStatusCode().is4xxClientError()) {
			var status = HttpStatus.valueOf(response.getStatusCode().value());
			var body = status == HttpStatus.BAD_REQUEST ? requestValidation(exception, request)
					: problem(status, status.name(), status.getReasonPhrase(), List.of(), request);
			return ResponseEntity.status(status).headers(response.getHeaders()).body(body);
		}
		var body = problem(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "The request could not be completed",
				List.of(), request);
		LOGGER.error("care_request_failed correlationId={} category={}", body.getProperties().get("correlationId"),
				exception.getClass().getName());
		return ResponseEntity.internalServerError().body(body);
	}

	private ProblemDetail problem(HttpStatus status, String code, String title,
			List<ApiException.FieldViolation> violations, HttpServletRequest request) {
		var problem = ProblemDetail.forStatusAndDetail(status, title);
		problem.setTitle(title);
		problem.setType(URI.create("/problems/" + code.toLowerCase().replace('_', '-')));
		problem.setProperty("code", code);
		problem.setProperty("correlationId", correlationId(request));
		if (!violations.isEmpty()) {
			problem.setProperty("violations", violations);
		}
		return problem;
	}

	private UUID correlationId(HttpServletRequest request) {
		try {
			var supplied = request.getHeader("X-Correlation-Id");
			return supplied == null ? UUID.randomUUID() : UUID.fromString(supplied);
		}
		catch (IllegalArgumentException exception) {
			return UUID.randomUUID();
		}
	}
}
