package com.vertex.api.config;

import com.vertex.model.dto.system.TradingConfigSaveDTO;
import com.vertex.model.vo.system.TradingConfigTestVO;
import com.vertex.model.vo.system.TradingConfigVO;

/**
 * 交易设置页面用的读写接口，所有方法只允许管理员调用。
 */
public interface ITradingConfigAdmin {

    TradingConfigVO get();

    /** 整批校验，一项不合格全部不保存 */
    TradingConfigVO save(TradingConfigSaveDTO dto);

    TradingConfigTestVO sendTestMessage();
}
