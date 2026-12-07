package com.ubp.rgd.proxy.filetransform;

import com.ubp.rgd.proxy.filetransform.config.FileTransformConfig;

public interface FileFormatTransformer {
    String format();

    void validate(FileTransformConfig config) throws java.io.IOException;

    String transform(String content, FileTransformConfig config) throws Exception;
}