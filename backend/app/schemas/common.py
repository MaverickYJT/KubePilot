from typing import Generic, TypeVar

from pydantic import BaseModel

T = TypeVar("T")


class ErrorDetail(BaseModel):
    code: str
    message: str


class ApiResponse(BaseModel, Generic[T]):
    code: str = "success"
    message: str = "Success"
    data: T | None = None
    error: ErrorDetail | None = None


class Page(BaseModel, Generic[T]):
    items: list[T]
    limit: int
    continue_token: str | None = None
