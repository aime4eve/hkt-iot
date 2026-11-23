package com.hkt.devicehub.interfaces;

import com.hkt.devicehub.application.UnprocessableEntityException;
import com.hkt.devicehub.application.command.CommandException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;

@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> badRequest(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of(
                "status", 400, "error", "Bad Request", "message", e.getMessage()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, Object>> validation(MethodArgumentNotValidException e) {
        String message = e.getBindingResult().getFieldErrors().stream()
                .map(f -> f.getField() + ": " + f.getDefaultMessage())
                .findFirst().orElse("validation failed");
        return ResponseEntity.badRequest().body(Map.of(
                "status", 400, "error", "Bad Request", "message", message));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, Object>> conflict(IllegalStateException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                "status", 409, "error", "Conflict", "message", e.getMessage()));
    }

    @ExceptionHandler(UnprocessableEntityException.class)
    public ResponseEntity<Map<String, Object>> unprocessable(UnprocessableEntityException e) {
        return ResponseEntity.unprocessableEntity().body(Map.of(
                "status", 422, "error", "Unprocessable Entity", "message", e.getMessage()));
    }

    /**
     * Command module boundary failures (plan Task 5): the pre-existing
     * three-field carrier is kept verbatim and one {@code code} field is
     * added — the machine code from the eight-code contract (command
     * api contract §3). The HTTP status rides with the code.
     */
    @ExceptionHandler(CommandException.class)
    public ResponseEntity<Map<String, Object>> command(CommandException e) {
        HttpStatus status = HttpStatus.valueOf(e.getHttpStatus());
        return ResponseEntity.status(status).body(Map.of(
                "status", status.value(),
                "error", status.getReasonPhrase(),
                "message", e.getMessage(),
                "code", e.getCode().name()));
    }
}
