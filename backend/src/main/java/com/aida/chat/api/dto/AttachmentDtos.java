package com.aida.chat.api.dto;

import com.aida.chat.store.ChatAttachmentEntity;

/**
 * 附件视图（M3.5）。
 *
 * <p>只把"展示与降级需要"的字段回给前端/agent：宽度高度页数可能为空——
 * 不知道就不编一个 0，否则前端会把 0 当成真实值渲染成 0x0。</p>
 */
public final class AttachmentDtos {

    private AttachmentDtos() {
    }

    public record AttachmentView(
            String id,
            String kind,
            String name,
            String mime,
            long sizeBytes,
            Integer width,
            Integer height,
            Integer pageCount,
            String caption,
            int sortNo
    ) {
        public static AttachmentView of(ChatAttachmentEntity entity) {
            return new AttachmentView(
                    entity.getId(),
                    entity.getKind(),
                    entity.getName(),
                    entity.getMime(),
                    entity.getSizeBytes() == null ? 0 : entity.getSizeBytes(),
                    entity.getWidth(),
                    entity.getHeight(),
                    entity.getPageCount(),
                    entity.getCaption(),
                    entity.getSortNo() == null ? 0 : entity.getSortNo());
        }
    }
}
