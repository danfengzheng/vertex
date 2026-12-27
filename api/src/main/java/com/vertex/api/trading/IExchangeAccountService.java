package com.vertex.api.trading;

import com.vertex.model.dto.trading.ExchangeAccountCreateDTO;
import com.vertex.model.dto.trading.ExchangeAccountUpdateDTO;
import com.vertex.model.entity.trading.PositionMode;
import com.vertex.model.vo.trading.AssetBalanceVO;
import com.vertex.model.vo.trading.ExchangeAccountVO;

import java.util.List;

/**
 * 交易所账户服务接口
 */
public interface IExchangeAccountService {

    Long create(ExchangeAccountCreateDTO dto);

    void update(ExchangeAccountUpdateDTO dto);

    void delete(Long id);

    ExchangeAccountVO getById(Long id);

    List<ExchangeAccountVO> list();

    boolean testConnection(Long id);

    /**
     * 查询账户全量资产余额（仅返回 free+locked > 0 的资产）
     */
    List<AssetBalanceVO> getBalance(Long id);

    /**
     * 不走缓存查询账户的合约持仓模式（双向 / 单向 / 查询失败）。
     * 用于启用/开自动交易 LIVE TARGET 前确认账户是双向持仓。
     *
     * @param accountId 交易所账户 ID
     * @return 持仓模式；账户不存在、非合约账户或查询失败时返回 UNKNOWN
     */
    PositionMode getPositionMode(Long accountId);
}
