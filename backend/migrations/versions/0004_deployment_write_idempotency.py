from alembic import op
import sqlalchemy as sa
from sqlalchemy.dialects import postgresql

revision = "0004_write_idempotency"
down_revision = "0003_audit_error_metadata"
branch_labels = None
depends_on = None


def upgrade() -> None:
    op.add_column("operation_audits", sa.Column("request_id", sa.String(length=128), nullable=True))
    op.add_column("operation_audits", sa.Column("request_fingerprint", sa.String(length=64), nullable=True))
    op.add_column(
        "operation_audits",
        sa.Column("result_data", sa.JSON().with_variant(postgresql.JSONB(astext_type=sa.Text()), "postgresql"), nullable=True),
    )
    op.create_unique_constraint("uq_operation_audits_request_id", "operation_audits", ["request_id"])


def downgrade() -> None:
    op.drop_constraint("uq_operation_audits_request_id", "operation_audits", type_="unique")
    op.drop_column("operation_audits", "result_data")
    op.drop_column("operation_audits", "request_fingerprint")
    op.drop_column("operation_audits", "request_id")
