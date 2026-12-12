from alembic import op
import sqlalchemy as sa
from sqlalchemy.dialects import postgresql

revision = "0002_operation_audits"
down_revision = "0001_initial"
branch_labels = None
depends_on = None


def upgrade() -> None:
    op.create_table(
        "operation_audits",
        sa.Column("id", sa.Integer(), autoincrement=True, nullable=False),
        sa.Column("action", sa.String(length=32), nullable=False),
        sa.Column("resource_type", sa.String(length=64), nullable=False),
        sa.Column("resource_name", sa.String(length=253), nullable=False),
        sa.Column("namespace", sa.String(length=63), nullable=False),
        sa.Column("operator", sa.String(length=255), nullable=False),
        sa.Column("status", sa.String(length=16), nullable=False),
        sa.Column("request_data", postgresql.JSONB(astext_type=sa.Text()), nullable=False),
        sa.Column("error_message", sa.String(length=512), nullable=True),
        sa.Column("created_at", sa.DateTime(timezone=True), server_default=sa.func.now(), nullable=False),
        sa.Column("updated_at", sa.DateTime(timezone=True), server_default=sa.func.now(), nullable=False),
        sa.PrimaryKeyConstraint("id"),
    )
    op.create_index("ix_operation_audits_action", "operation_audits", ["action"])
    op.create_index("ix_operation_audits_resource_name", "operation_audits", ["resource_name"])
    op.create_index("ix_operation_audits_namespace", "operation_audits", ["namespace"])
    op.create_index("ix_operation_audits_status", "operation_audits", ["status"])


def downgrade() -> None:
    op.drop_index("ix_operation_audits_status", table_name="operation_audits")
    op.drop_index("ix_operation_audits_namespace", table_name="operation_audits")
    op.drop_index("ix_operation_audits_resource_name", table_name="operation_audits")
    op.drop_index("ix_operation_audits_action", table_name="operation_audits")
    op.drop_table("operation_audits")
