package com.guo.service.knowledgeService.impl;

import com.guo.common.PageResult;
import com.guo.entity.KnowledgeFile;
import com.guo.mapper.KnowledgeFileMapper;
import com.guo.service.knowledgeService.KnowledgeService;
import com.guo.service.parse.DocumentParseService;
import com.guo.service.parse.TextCleaningService;
import com.guo.service.vector.MilvusVectorStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.DigestUtils;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.UUID;

/**
 * 知识库文件管理服务实现
 * <p>
 * 文件本体存储于 uploadFiles 目录，数据库仅存元信息。
 * 支持 pdf / word / excel 上传、下载、增删改查。
 *
 * @author gcs
 * @create 2026-09-29
 */
@Slf4j
@Service
public class KnowledgeServiceImpl implements KnowledgeService {

    /** 上传文件大小上限（与 application.yml 的 multipart.max-file-size 保持一致） */
    private static final long MAX_FILE_SIZE = 50 * 1024 * 1024L;

    /** 上传根目录（默认项目根目录/uploadFiles） */
    @Value("${knowledge.upload-dir:${user.dir}/uploadFiles}")
    private String uploadDir;

    @Autowired
    private KnowledgeFileMapper knowledgeFileMapper;

    @Autowired
    private DocumentParseService documentParseService;

    @Autowired
    private TextCleaningService textCleaningService;

    @Autowired
    private MilvusVectorStore milvusVectorStore;

    @Override
    public void upload(MultipartFile file, String title, String category, String author, String status) {
        // 1. 空文件校验
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("上传文件不能为空");
        }
        if (file.getSize() > MAX_FILE_SIZE) {
            throw new IllegalArgumentException("文件大小超出限制，最大 50MB");
        }

        // 2. 基于魔数校验真实文件类型（不信任后缀名/Content-Type）
        String originalName = resolveOriginalName(file.getOriginalFilename());
        String fileType = detectFileType(file, originalName);

        // 3. 存储文件本体（存储名用 UUID，杜绝路径穿越；扩展名由真实类型决定）
        String storedName = UUID.randomUUID().toString().replace("-", "") + "." + defaultExt(fileType);
        String relativePath = "uploadFiles/" + storedName;
        saveToDisk(storedName, file);

        // 4. 组装元数据入库
        KnowledgeFile entity = new KnowledgeFile();
        entity.setTitle(StringUtils.hasText(title) ? title : originalName);
        entity.setCategory(StringUtils.hasText(category) ? category : "其他");
        entity.setAuthor(StringUtils.hasText(author) ? author : "");
        entity.setStatus(StringUtils.hasText(status) ? status : "草稿");
        entity.setViewCount(0);
        entity.setFileType(fileType);
        entity.setFileName(originalName);
        entity.setStoredName(storedName);
        entity.setFilePath(relativePath);
        entity.setFileSize(file.getSize());

        knowledgeFileMapper.insert(entity);
        log.info("知识文件上传成功，id: {}, 类型: {}, 文件名: {}", entity.getId(), fileType, originalName);

        // 5. 解析并写入向量索引（失败不阻断文件入库，仅告警日志）
        indexVector(entity);
    }

    @Override
    public PageResult<KnowledgeFile> list(String keyword, String category, int page, int pageSize) {
        if (page <= 0) {
            page = 1;
        }
        if (pageSize <= 0) {
            pageSize = 10;
        }
        // 限制分页上限，避免 offset 溢出与超大页查询
        pageSize = Math.min(pageSize, 200);
        page = Math.min(page, 100000);
        int offset = (page - 1) * pageSize;
        List<KnowledgeFile> records = knowledgeFileMapper.selectPage(keyword, category, offset, pageSize);
        long total = knowledgeFileMapper.countList(keyword, category);
        return PageResult.of(records, total);
    }

    @Override
    public KnowledgeFile detail(Long id) {
        KnowledgeFile entity = knowledgeFileMapper.selectById(id);
        if (entity == null) {
            return null;
        }
        knowledgeFileMapper.increaseViewCount(id);
        entity.setViewCount(entity.getViewCount() == null ? 1 : entity.getViewCount() + 1);
        return entity;
    }

    @Override
    public KnowledgeFile getById(Long id) {
        return knowledgeFileMapper.selectById(id);
    }

    @Override
    @Transactional
    public void update(KnowledgeFile entity, MultipartFile file) {
        KnowledgeFile exists = knowledgeFileMapper.selectById(entity.getId());
        if (exists == null) {
            throw new IllegalArgumentException("记录不存在，id: " + entity.getId());
        }

        boolean fileChanged = false;
        if (file != null && !file.isEmpty()) {
            String originalName = resolveOriginalName(file.getOriginalFilename());
            if (!isSameFile(file, exists.getStoredName())) {
                // 内容确实变化，走换文件流程
                fileChanged = true;
            } else if (!originalName.equals(exists.getFileName())) {
                // 内容一致但展示名变化，仅同步展示名，不换文件、不重建索引
                entity.setFileName(originalName);
            }
        }

        // 内容确实变化时才校验类型、落盘并更新文件相关字段
        if (fileChanged) {
            if (file.getSize() > MAX_FILE_SIZE) {
                throw new IllegalArgumentException("文件大小超出限制，最大 50MB");
            }
            String originalName = resolveOriginalName(file.getOriginalFilename());
            String fileType = detectFileType(file, originalName);
            String storedName = UUID.randomUUID().toString().replace("-", "") + "." + defaultExt(fileType);
            saveToDisk(storedName, file);

            entity.setFileType(fileType);
            entity.setFileName(originalName);
            entity.setStoredName(storedName);
            entity.setFilePath("uploadFiles/" + storedName);
            entity.setFileSize(file.getSize());
        }

        knowledgeFileMapper.update(entity);

        // 仅当文件变化时才重建索引，避免同一文档产生重复向量
        if (fileChanged) {
            // 旧物理文件与旧向量的清理均为尽力而为，失败不影响元数据更新结果
            deleteDiskFile(exists.getStoredName());
            try {
                milvusVectorStore.deleteByKnowledgeId(exists.getId());
            } catch (Exception e) {
                log.warn("旧向量清理失败，id: {}", exists.getId(), e);
            }
            indexVector(entity);
        }
    }

    @Override
    @Transactional
    public void delete(Long id) {
        KnowledgeFile exists = knowledgeFileMapper.selectById(id);
        if (exists == null) {
            throw new IllegalArgumentException("记录不存在，id: " + id);
        }
        knowledgeFileMapper.deleteById(id);
        // 磁盘文件与向量清理均尽力而为，失败不影响删除结果
        deleteDiskFile(exists.getStoredName());
        try {
            milvusVectorStore.deleteByKnowledgeId(id);
        } catch (Exception e) {
            log.warn("向量清理失败，id: {}", id, e);
        }
        log.info("知识文件已删除，id: {}, 文件名: {}", id, exists.getFileName());
    }

    @Override
    public File resolveFile(String storedName) {
        Path path = Paths.get(uploadDir, storedName);
        return path.toFile();
    }

    // ==================== 私有工具 ====================

    /**
     * 解析已落盘文档并写入 Milvus 向量索引
     * <p>
     * 全流程：Tika 解析 → 双层清洗 → 切片 → 嵌入 → 入库。
     * 向量化失败不影响文件元数据入库，仅记录告警日志，便于后续补偿重试。
     */
    private void indexVector(KnowledgeFile entity) {
        File source = resolveFile(entity.getStoredName());
        if (source == null || !source.exists()) {
            log.warn("向量化异常：文件不存在，id: {}, storedName: {}", entity.getId(), entity.getStoredName());
            return;
        }
        try (InputStream in = Files.newInputStream(source.toPath())) {
            String rawText = documentParseService.parse(in, entity.getFileName());
            String cleanText = textCleaningService.clean(rawText);
            if (StringUtils.hasText(cleanText)) {
                milvusVectorStore.indexFile(entity, cleanText);
            } else {
                log.warn("文档解析后无有效文本，跳过向量化，id: {}", entity.getId());
            }
        } catch (Exception e) {
            log.error("文档向量化失败，id: {}, 文件名: {}", entity.getId(), entity.getFileName(), e);
        }
    }

    /**
     * 基于魔数检测文件真实类型（委托 Tika），读取失败转为系统异常
     */
    private String detectFileType(MultipartFile file, String originalName) {
        try (InputStream in = file.getInputStream()) {
            return documentParseService.detectAllowedType(in, originalName);
        } catch (IOException e) {
            throw new IllegalStateException("文件读取失败", e);
        }
    }

    /**
     * 原始文件名为空时兜底，避免后续存储/展示出现 null
     */
    private String resolveOriginalName(String originalName) {
        return StringUtils.hasText(originalName) ? originalName : "unnamed";
    }

    /**
     * 原文件名无后缀时，按业务类型给出默认磁盘扩展名
     */
    private String defaultExt(String fileType) {
        switch (fileType) {
            case "pdf":
                return "pdf";
            case "word":
                return "docx";
            default:
                return "xlsx"; // excel
        }
    }

    /**
     * 判断上传文件与已落盘文件内容是否一致（先比大小快速短路，再比 MD5）
     */
    private boolean isSameFile(MultipartFile file, String existingStoredName) {
        File existing = resolveFile(existingStoredName);
        if (existing == null || !existing.exists()) {
            return false;
        }
        if (file.getSize() != existing.length()) {
            return false;
        }
        String newMd5 = md5(file);
        String oldMd5 = md5(existing);
        return newMd5 != null && newMd5.equals(oldMd5);
    }

    private String md5(MultipartFile file) {
        try (InputStream in = file.getInputStream()) {
            return DigestUtils.md5DigestAsHex(in);
        } catch (IOException e) {
            throw new IllegalStateException("文件读取失败", e);
        }
    }

    private String md5(File file) {
        try (InputStream in = Files.newInputStream(file.toPath())) {
            return DigestUtils.md5DigestAsHex(in);
        } catch (IOException e) {
            log.warn("旧文件 MD5 计算失败: {}", file.getName(), e);
            return null;
        }
    }

    /**
     * 将上传文件写入 uploadFiles 目录
     */
    private void saveToDisk(String storedName, MultipartFile file) {
        try {
            Path uploadPath = Paths.get(uploadDir);
            if (!Files.exists(uploadPath)) {
                Files.createDirectories(uploadPath);
            }
            Path target = uploadPath.resolve(storedName);
            file.transferTo(target);
            log.debug("文件已保存: {}", target.toAbsolutePath());
        } catch (IOException e) {
            throw new IllegalStateException("文件存储失败", e);
        }
    }

    /**
     * 删除磁盘上的物理文件（找不到不报错）
     */
    private void deleteDiskFile(String storedName) {
        if (!StringUtils.hasText(storedName)) {
            return;
        }
        try {
            Path path = Paths.get(uploadDir, storedName);
            Files.deleteIfExists(path);
        } catch (IOException e) {
            log.warn("物理文件删除失败，storedName: {}", storedName, e);
        }
    }
}