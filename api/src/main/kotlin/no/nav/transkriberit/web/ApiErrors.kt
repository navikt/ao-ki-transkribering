package no.nav.transkriberit.web

import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.HttpRequestMethodNotSupportedException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.servlet.resource.NoResourceFoundException

/** An error with the `{"detail": ...}` body the web app expects (FastAPI's HTTPException shape). */
class ApiException(val status: HttpStatus, val detail: String) : RuntimeException(detail)

fun errorBody(detail: String) = mapOf("detail" to detail)

@RestControllerAdvice
class ApiErrors {
    @ExceptionHandler(ApiException::class)
    fun api(exception: ApiException) = ResponseEntity.status(exception.status).body(errorBody(exception.detail))

    @ExceptionHandler(NoResourceFoundException::class)
    fun notFound() = ResponseEntity.status(HttpStatus.NOT_FOUND).body(errorBody("Not Found"))

    @ExceptionHandler(HttpRequestMethodNotSupportedException::class)
    fun methodNotAllowed() = ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).body(errorBody("Method Not Allowed"))
}
