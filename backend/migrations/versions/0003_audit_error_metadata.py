from alembic import op
import sqlalchemy as sa

revision = "0003_audit_error_metadata"
down_revision = "0002_operation_audits"
branch_labels = None
depends_on = None


def upgrade() -> None:
    op.add_column("operation_audits", sa.Column("error_type", sa.String(length=128), nullable=True))
    op.add_column("operation_audits", sa.Column("finished_at", sa.DateTime(timezone=True), nullable=True))


def downgrade() -> None:
    op.drop_column("operation_audits", "finished_at")
    op.drop_column("operation_audits", "error_type")
