package k8s

import "fmt"

type APIError struct {
	StatusCode     int
	Code           string
	OutcomeUnknown bool
	Message        string
}

func (e *APIError) Error() string {
	if e.Message != "" {
		return e.Message
	}
	return fmt.Sprintf("kubernetes api error: %d", e.StatusCode)
}

func ErrUnavailable() *APIError {
	return &APIError{StatusCode: 503, Code: "kubernetes_unavailable", OutcomeUnknown: false}
}

func ErrConflict() *APIError {
	return &APIError{StatusCode: 409, Code: "kubernetes_error", OutcomeUnknown: false}
}

func ErrInvalid(msg string) *APIError {
	return &APIError{StatusCode: 422, Code: "kubernetes_error", OutcomeUnknown: false, Message: msg}
}
