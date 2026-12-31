package com.wuling.product.service;

import com.wuling.common.exception.BusinessException;
import com.wuling.product.dto.AdminProductDTO;
import com.wuling.product.entity.Product;
import com.wuling.product.entity.ProductCategory;
import com.wuling.product.mapper.ProductCategoryMapper;
import com.wuling.product.mapper.ProductMapper;
import com.wuling.product.mapper.ProductSpecMapper;
import com.wuling.product.mapper.ProductStoreMapper;
import com.wuling.product.port.SubjectQueryPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AdminProductWriteServiceSupplierTest {

    private ProductMapper products;
    private Product existing;
    private AdminProductWriteService service;

    @BeforeEach
    void setUp() {
        products = mock(ProductMapper.class);
        ProductCategoryMapper categories = mock(ProductCategoryMapper.class);
        ProductQueryService query = mock(ProductQueryService.class);
        SubjectQueryPort subjects = mock(SubjectQueryPort.class);
        service = new AdminProductWriteService(products, mock(ProductSpecMapper.class),
                mock(ProductStoreMapper.class), categories, query, subjects);

        SubjectQueryPort.SubjectView supplier = new SubjectQueryPort.SubjectView();
        supplier.setId(10L);
        supplier.setSubjectType("SUPPLIER");
        when(subjects.findById(10L)).thenReturn(supplier);
        SubjectQueryPort.SubjectView store = new SubjectQueryPort.SubjectView();
        store.setId(20L);
        store.setSubjectType("STORE");
        when(subjects.findById(20L)).thenReturn(store);

        ProductCategory category = new ProductCategory();
        category.setType("CATEGORY");
        when(categories.selectById(2L)).thenReturn(category);
        existing = new Product();
        existing.setId(1L);
        existing.setCategoryId(2L);
        existing.setOnSale(1);
        when(products.selectById(1L)).thenReturn(existing);
        when(query.getAdminProduct(any())).thenReturn(new AdminProductDTO());
    }

    @Test
    void existingOnSaleProductCanBindItsSupplier() {
        service.update(1L, Map.of("supplierSubjectId", 10L, "name", "茶饮", "onSale", "on"));
        assertEquals(10L, existing.getSupplierSubjectId());
        verify(products).updateById(existing);
    }

    @Test
    void legacyOnSaleProductCanStillEditOtherFieldsWithoutSupplier() {
        service.update(1L, Map.of("name", "茶饮新名称", "onSale", "on"));
        assertEquals("茶饮新名称", existing.getName());
        assertNull(existing.getSupplierSubjectId());
        verify(products).updateById(existing);
    }

    @Test
    void wrongSubjectTypeCannotBeAssignedEvenWhenOffSale() {
        existing.setOnSale(0);
        assertThrows(BusinessException.class,
                () -> service.update(1L, Map.of("supplierSubjectId", 20L)));
        verify(products, never()).updateById(any(Product.class));
    }

    @Test
    void changingOffSaleProductToOnSaleRequiresSupplier() {
        existing.setOnSale(0);
        assertThrows(BusinessException.class, () -> service.update(1L, Map.of("onSale", "on")));
        verify(products, never()).updateById(any(Product.class));
    }

    @Test
    void explicitPutOnSaleRequiresSupplierEvenForLegacyOnSaleProduct() {
        assertThrows(BusinessException.class, () -> service.updateOnSale(1L, "on"));
        verify(products, never()).updateById(any(Product.class));
    }

    @Test
    void newOnSaleProductRequiresSupplier() {
        when(products.selectCount(any())).thenReturn(0L);
        assertThrows(BusinessException.class, () -> service.create(Map.of(
                "productId", "NEW-TEA", "name", "茶饮", "categoryId", 2L, "onSale", "on")));
        verify(products, never()).insert(any(Product.class));
    }

    @Test
    void explicitPutOnSaleAcceptsValidSupplier() {
        existing.setOnSale(0);
        existing.setSupplierSubjectId(10L);
        service.updateOnSale(1L, "on");
        assertEquals(1, existing.getOnSale());
        verify(products).updateById(existing);
    }

    @Test
    void missingSupplierIsAllowedForNewOffSaleProduct() {
        when(products.selectCount(any())).thenReturn(0L);
        service.create(Map.of("productId", "NEW-TEA", "name", "茶饮", "categoryId", 2L, "onSale", "off"));
        verify(products).insert(any(Product.class));
    }
}
